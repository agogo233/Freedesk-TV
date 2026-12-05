package com.freedesk.tv

import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import android.view.KeyEvent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class MigrationExportDraftDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun privateDraftSurvivesNewReaderAndRejectsTamperingTraversalAndOversizeInput() {
        val first = MigrationExportDraft(context)
        val text = JSONObject().put("schemaVersion", 2).put("owned-note", "x".repeat(2 * 1024 * 1024)).toString()
        val token = first.stage(text)
        try {
            val second = MigrationExportDraft(context)
            assertEquals(text, second.read(token).toString(Charsets.UTF_8))
            assertTrue(runCatching { second.read("../outside") }.isFailure)
            second.clear("../outside")
            assertTrue(runCatching { second.stage("x".repeat(8 * 1024 * 1024 + 1)) }.isFailure)
            assertEquals(text, second.read(token).toString(Charsets.UTF_8))
            File(context.filesDir, "migration-export-drafts/$token.json").writeText("owned tampered data")
            assertTrue(runCatching { second.read(token) }.isFailure)
            proof("migration-draft-integrity.json", JSONObject().put("newReaderSameBytes", true).put("hashChangeRejected", true)
                .put("unsafeTokenRejected", true).put("eightMiBLimit", true))
        } finally { first.clear(token) }
    }

    @Test fun actualActivityRecreationKeepsSmallStateAndRestoresPendingSaveCancellation() = runBlocking<Unit> {
        assumeTrue(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json").addCategory(Intent.CATEGORY_OPENABLE)
            .resolveActivity(context.packageManager) != null)
        val first = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        val document = JSONObject().put("schemaVersion", 2).put("owned-note", "x".repeat(2 * 1024 * 1024)).toString()
        var replacement: MainActivity? = null
        var token: String? = null
        var phase = "launch"
        try {
            withContext(Dispatchers.Main) { first.saveMigration(document) }
            withTimeout(10_000) {
                while (instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString().let { it == null || it == context.packageName }) delay(60)
            }
            val state = Bundle()
            phase = "capture-state"
            withContext(Dispatchers.Main) { instrumentation.callActivityOnSaveInstanceState(first, state) }
            token = state.getString("migrationDraft")!!
            assertTrue(MigrationExportDraft.valid(token!!))
            assertEquals(document, MigrationExportDraft(context).read(token!!).toString(Charsets.UTF_8))
            val parcel = Parcel.obtain()
            val stateBytes = try { parcel.writeBundle(state); parcel.dataSize() } finally { parcel.recycle() }
            assertTrue("Large document must not enter Activity Bundle: $stateBytes", stateBytes < 256 * 1024)
            withContext(Dispatchers.Main) { first.recreate() }
            phase = "wait-destroy-behind-picker"
            withTimeout(10_000) { while (!first.isDestroyed) delay(60) }
            assertEquals(document, MigrationExportDraft(context).read(token!!).toString(Charsets.UTF_8))
            phase = "cancel-picker-and-keyboard"
            // The first Back can dismiss the save-name keyboard without closing DocumentsUI.
            for (attempt in 0 until 3) {
                if (instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName) break
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                delay(400)
                instrumentation.uiAutomation.clearCache()
            }
            withTimeout(10_000) {
                while (instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() != context.packageName) {
                    delay(60); instrumentation.uiAutomation.clearCache()
                }
            }
            phase = "wait-replacement"
            replacement = withContext(Dispatchers.IO) { monitor.waitForActivityWithTimeout(10_000) } as? MainActivity
            assertNotNull("Recreated main activity must resume", replacement)
            assertNotSame(first, replacement)
            phase = "wait-restored-cancel"
            withTimeout(10_000) { while (runCatching { MigrationExportDraft(context).read(token!!) }.isSuccess) delay(60) }
            val restoredState = Bundle()
            withContext(Dispatchers.Main) { instrumentation.callActivityOnSaveInstanceState(replacement!!, restoredState) }
            assertNull(restoredState.getString("migrationDraft"))
            proof("migration-draft-recreation.json", JSONObject().put("systemSavePickerOpened", true).put("actualActivityRecreated", true)
                .put("draftBytes", document.toByteArray().size).put("savedStateBytes", stateBytes)
                .put("draftSurvivedRecreation", true).put("restoredCancelClearedDraft", true))
        } catch (failure: Throwable) {
            File(context.filesDir, "migration-draft-recreation-failure.json").writeText(JSONObject().put("phase", phase)
                .put("firstDestroyed", first.isDestroyed).put("firstFinishing", first.isFinishing)
                .put("rootPackage", instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString())
                .put("draftStillReadable", token?.let { runCatching { MigrationExportDraft(context).read(it) }.isSuccess })
                .put("generatedAtMs", System.currentTimeMillis()).toString(2))
            throw failure
        } finally {
            if (instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() != context.packageName)
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            withContext(Dispatchers.Main) { replacement?.finish(); if (!first.isDestroyed) first.finish() }
            instrumentation.removeMonitor(monitor)
            MigrationExportDraft(context).clear(token)
        }
    }
    private fun proof(name: String, fields: JSONObject) {
        fields.put("status", "passed").put("generatedAtMs", System.currentTimeMillis()).put("ownedDraftOnly", true)
        File(context.filesDir, name).writeText(fields.toString(2))
    }
}
