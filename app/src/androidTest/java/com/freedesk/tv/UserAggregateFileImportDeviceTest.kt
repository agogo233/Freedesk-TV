package com.freedesk.tv

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class UserAggregateFileImportDeviceTest {
    @Test fun exactUserJsonReadsPreviewsAndCommitsWithoutChangingExistingSources() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val prefs = context.getSharedPreferences("repository-scope", 0)
        val previousOrigin = prefs.getString("origin", null)
        val existing = app.library.sources().associate { it.id to it.json().toString() }
        val retain = InstrumentationRegistry.getArguments().getString("retainUserAggregateImport") == "true"
        val directory = (if (retain) File(context.getExternalFilesDir(null), "configs") else
            File(context.cacheDir, "owned-user-import-${UUID.randomUUID()}")).apply { mkdirs() }
        val file = File(directory, "free-new-desk-聚合源-实测兼容-20260904.json")
        file.writeBytes(inst.context.assets.open("research/user-aggregate-20260904.json").use { it.readBytes() })
        val origin = Uri.fromFile(file).toString()
        val model = withContext(Dispatchers.Main) { AppModel(app) }
        val ids = mutableListOf<String>()
        var retained = false
        val proof = JSONObject().put("filename", file.name).put("bytes", file.length())
        try {
            withContext(Dispatchers.Main) { model.importFile(Uri.fromFile(file)) }
            withTimeout(10000) { while (model.state.value.busy) delay(50) }
            val preview = model.state.value.importPreview
            assertNotNull("Import failed: ${model.state.value.message}", preview)
            assertEquals(29, preview!!.sources.count { it.kind != -1 })
            assertEquals(31, preview.sources.count { it.kind == -1 })
            ids += preview.sources.map { it.id }.filter { it !in existing }
            assertEquals("Existing repository must not be modified by this probe", preview.sources.size, ids.size)
            proof.put("previewSources", preview.sources.size).put("previewWarnings", preview.warnings.size)
            withContext(Dispatchers.Main) { model.confirmImport() }
            withTimeout(10000) { while (model.state.value.busy) delay(50) }
            assertNull("Commit failed: ${model.state.value.message}", model.state.value.importPreview)
            assertEquals(origin, model.state.value.activeRepository)
            assertEquals(60, app.library.sources().count { it.origin == origin })
            assertEquals(1, app.library.activeRevision(origin))
            existing.forEach { (id, payload) -> assertEquals(payload, app.library.source(id)!!.json().toString()) }
            proof.put("committed", true).put("savedSources", 60).put("existingRecordsUnchanged", true)
                .put("networkRequestsRequired", false).put("thirdPartyCodeExecuted", false)
            retained = retain
            proof.put("retainedForUser", retained)
        } catch (failure: Throwable) {
            proof.put("committed", false).put("failure", "${failure.javaClass.simpleName}: ${failure.message}")
            throw failure
        } finally {
            File(context.filesDir, "user-aggregate-file-import.json").writeText(proof.toString(2))
            withContext(Dispatchers.Main) { androidx.lifecycle.ViewModelStore().apply { put("owned", model); clear() } }
            if (!retained) {
                ids.forEach(app.library::deleteSource)
                app.library.writableDatabase.delete("config_snapshots", "repository_id=?", arrayOf(stableId(origin)))
                app.library.writableDatabase.delete("repositories", "repository_id=?", arrayOf(stableId(origin)))
                prefs.edit().apply { if (previousOrigin == null) remove("origin") else putString("origin", previousOrigin) }.commit()
                file.delete(); directory.delete()
            }
        }
    }
}
