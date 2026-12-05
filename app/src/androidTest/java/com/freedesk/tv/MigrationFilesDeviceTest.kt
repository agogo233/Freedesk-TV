package com.freedesk.tv

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

class MigrationFilesDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val library get() = (context.applicationContext as FreedeskApplication).library
    private fun document() = JSONObject().put("schemaVersion", 2).put("favorites", JSONArray().put(
        Media("owned-migration-${UUID.randomUUID()}", "owned", "owned", "Owned migration file").json())).toString()
    private suspend fun node(text: String): AccessibilityNodeInfo = withTimeout(10_000) {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || node.text?.toString() == text) return node
            repeat(node.childCount) { find(node.getChild(it))?.let { return it } }; return null
        }
        while (true) {
            instrumentation.uiAutomation.clearCache()
            find(instrumentation.uiAutomation.rootInActiveWindow)?.let { return@withTimeout it }
            delay(60)
        }
        error("unreachable")
    }
    private suspend fun activity(block: suspend (MainActivity, AppModel) -> Unit) {
        instrumentation.setInTouchMode(false)
        val current = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try { block(current, ViewModelProvider(current)[AppModel::class.java]) }
        finally { withContext(Dispatchers.Main) { current.finish() }; withTimeout(10_000) { while (!current.isDestroyed) delay(60) } }
    }
    private suspend fun preview(model: AppModel) = withTimeout(10_000) { while (model.state.value.migrationPreview == null) delay(60) }
    private fun favorites() = library.favorites().map { it.id }.toSet()

    @Test fun fallbackBrowserReadsOwnedMigrationFileAndOnlyPreviewsUntilConfirmed() = runBlocking<Unit> {
        val directory = File(context.getExternalFilesDir(null), "migrations").apply { mkdirs() }
        val file = File(directory, "owned-migration-${UUID.randomUUID()}.json").apply { writeText(document()) }
        val original = favorites()
        try { activity { current, model ->
            withContext(Dispatchers.Main) { current.importMigrationFile(preferSystem = false) }
            node("选择迁移包 · 存储位置")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            node("文件 · ${file.name}").performAction(AccessibilityNodeInfo.ACTION_CLICK)
            preview(model); assertEquals(1, model.state.value.migrationPreview!!.favorites)
            node("迁移包预览"); assertEquals(original, favorites())
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            withTimeout(10_000) { while (model.state.value.migrationPreview != null) delay(60) }
            assertEquals(original, favorites())
        } } finally { file.delete() }
        proof("migration-files-browser.json", "fallbackBrowserOpened", "remoteOpensFirstDirectory", "ownedFilePreview", "cancelDoesNotApply")
    }

    @Test fun fallbackExportCanBeReadBackThroughRecentEntryWithoutApplyingToUserData() = runBlocking<Unit> {
        val preferences = context.getSharedPreferences(MigrationFiles.PREFERENCES, 0)
        val previous = preferences.getString(MigrationFiles.LAST_EXPORT, null)
        val previousUri = MigrationFiles.latest(context)?.uri
        val text = document(); val original = favorites()
        var saved: MigrationFiles.Exported? = null
        try { activity { current, model ->
            withContext(Dispatchers.Main) { current.saveMigration(text, preferSystem = false) }
            withTimeout(10_000) { while (MigrationFiles.latest(context)?.uri.let { it == null || it == previousUri }) delay(60) }
            saved = MigrationFiles.latest(context)!!
            if (Build.VERSION.SDK_INT >= 29) assertEquals("content", saved!!.uri.scheme)
            assertEquals(text, context.contentResolver.openInputStream(saved!!.uri)!!.use { it.readBytes().toString(Charsets.UTF_8) })
            withContext(Dispatchers.Main) { current.importMigrationFile(preferSystem = false) }
            node("选择迁移包 · 存储位置")
            node("文件 · 最近导出的迁移包 · ${saved!!.name}").performAction(AccessibilityNodeInfo.ACTION_CLICK)
            preview(model); assertEquals(1, model.state.value.migrationPreview!!.favorites)
            assertEquals(original, favorites())
            withContext(Dispatchers.Main) { model.dismissMigration() }
            proof("migration-files-export.json", "ownedExportOnly", "fallbackExportSaved", "recentEntryReadsSameBytes", "previewDoesNotApply")
        } } finally {
            saved?.let { item ->
                // Delete only the export whose exact owned fixture bytes were just verified.
                if (runCatching { context.contentResolver.openInputStream(item.uri)?.use { it.readBytesBounded(8 * 1024 * 1024).toString(Charsets.UTF_8) } }.getOrNull() == text) {
                    if (item.uri.scheme == "content") context.contentResolver.delete(item.uri, null, null)
                    else File(requireNotNull(item.uri.path)).delete()
                }
            }
            preferences.edit().apply { if (previous == null) remove(MigrationFiles.LAST_EXPORT) else putString(MigrationFiles.LAST_EXPORT, previous) }.commit()
        }
    }

    @Test fun unsupportedUrisOversizeFilesAndWrongExtensionsCannotCreateMigrationPreview() = runBlocking<Unit> {
        val directory = File(context.cacheDir, "owned-migration-${UUID.randomUUID()}").apply { mkdirs() }
        val original = favorites()
        try { activity { current, model ->
            File(directory, "owned.JSON").writeText(document()); File(directory, "owned.txt").writeText(document())
            File(directory, "ignored.m3u").writeText("#EXTM3U")
            val large = File(directory, "oversize.json")
            java.io.RandomAccessFile(large, "rw").use { it.setLength(8L * 1024 * 1024 + 1) }
            val browser = ConfigFileBrowser(current, kotlinx.coroutines.CoroutineScope(Dispatchers.Main), migration = true, select = {})
            assertEquals(setOf("owned.JSON", "owned.txt", "oversize.json"), browser.list(Uri.fromFile(directory), Uri.fromFile(directory)).map { it.name }.toSet())
            withContext(Dispatchers.Main) { current.readMigration(Uri.parse("https://example.org/not-a-local-file")) }
            assertTrue(model.state.value.message.contains("不支持")); assertNull(model.state.value.migrationPreview)
            withContext(Dispatchers.Main) { current.readMigration(Uri.fromFile(large)) }
            withTimeout(10_000) { while (!model.state.value.message.contains("迁移包读取失败")) delay(60) }
            assertNull(model.state.value.migrationPreview); assertEquals(original, favorites())
        } } finally { directory.listFiles().orEmpty().forEach { it.delete() }; directory.delete() }
        proof("migration-files-negative.json", "unsupportedUriRejected", "eightMiBLimit", "jsonTxtFilter", "noAutomaticMutation")
    }

    @Test fun systemImportPickerCanBeCancelledWithoutCreatingMigrationPreview() = runBlocking<Unit> {
        assumeTrue(listOf(Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT).any {
            Intent(it).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE).resolveActivity(context.packageManager) != null })
        val original = favorites()
        activity { current, model ->
            withContext(Dispatchers.Main) { current.importMigrationFile() }
            withTimeout(10_000) { while (instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString().let { it == null || it == context.packageName }) delay(60) }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            withTimeout(10_000) { while (instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() != context.packageName) delay(60) }
            assertNull(model.state.value.migrationPreview); assertEquals(original, favorites())
        }
        proof("migration-files-system-cancel.json", "systemPickerOpened", "cancelDoesNotPreview", "noAutomaticMutation")
    }
    private fun proof(name: String, vararg checks: String) {
        val result = JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis()).put("ownedFixturesOnly", true)
        checks.forEach { result.put(it, true) }; File(context.filesDir, name).writeText(result.toString(2))
    }
}
