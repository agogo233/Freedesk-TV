package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class MigrationDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun media(id: String, title: String = "Owned") = Media(id, "owned-source", "recording-$id", title,
        lines = listOf(PlayLine("owned", listOf(Episode("episode", "https://example.org/video?token=OWNED_SECRET")))))

    private fun isolated(block: (LibraryStore, LibraryStore, File) -> Unit) {
        val suffix = UUID.randomUUID().toString()
        val firstName = "migration-owned-a-$suffix.db"; val secondName = "migration-owned-b-$suffix.db"
        val first = LibraryStore(context, firstName); val second = LibraryStore(context, secondName)
        val backups = File(context.cacheDir, "migration-owned-$suffix")
        try { block(first, second, backups) }
        finally {
            first.close(); second.close(); context.deleteDatabase(firstName); context.deleteDatabase(secondName)
            check(backups.canonicalFile.parentFile == context.cacheDir.canonicalFile && backups.name.startsWith("migration-owned-"))
            backups.deleteRecursively()
        }
    }

    @Test fun realDatabaseRoundTripMergesConflictsAndNeverRestoresApprovals() = isolated { original, destination, backups ->
        val imported = media("favorite", "Imported")
        original.favorite(imported, true); original.saveHistory(imported, "episode", 1200, 9000)
        val source = Source("owned-source", "Owned", "https://example.org/api?token=OWNED_SECRET", 1,
            headers = mapOf("Authorization" to "OWNED_SECRET"), siteConfig = "{\"password\":\"OWNED_SECRET\"}",
            runtimeSha256 = "a".repeat(64), runtimeApprovedAt = 100, webParseApproved = true)
        original.saveSources(listOf(source))
        val playlistId = original.createPlaylist("Shared name")
        original.rememberSearch("Original search")
        val exported = Migration.export(original)
        assertFalse(exported.contains("OWNED_SECRET")); assertEquals(2, Migration.preview(exported).schemaVersion)
        assertEquals("favorite", JSONObject(exported).getJSONArray("favorites").getJSONObject(0).getString("id"))

        destination.favorite(media("favorite", "Local"), true)
        destination.favorite(media("unrelated", "Untouched"), true)
        destination.rememberSearch("Local search")
        val localPlaylist = destination.createPlaylist("shared NAME")
        Migration.apply(destination, backups, exported)
        assertEquals("Local", destination.favorites().single { it.id == "favorite" }.title)
        assertEquals(localPlaylist, destination.playlists().single().id)
        assertEquals(setOf("Original search", "Local search"), destination.searches().toSet())
        val restored = destination.source(source.id)!!
        assertFalse(restored.enabled); assertFalse(restored.runtimeApproved); assertFalse(restored.webParseApproved)
        assertTrue(restored.headers.isEmpty()); assertEquals("", restored.siteConfig)
        assertEquals(1200L, destination.history().single().position)
        assertEquals("", destination.history().single().media.lines.first().episodes.first().url)
        val privateBackup = JSONObject(backups.listFiles()!!.single().readText())
        assertTrue(privateBackup.getBoolean("privateRollback"))
        assertEquals(2, privateBackup.getJSONArray("favorites").length())

        Migration.apply(destination, backups, exported, replaceConflicts = true)
        assertEquals("Imported", destination.favorites().single { it.id == "favorite" }.title)
        assertTrue(destination.favorites().any { it.id == "unrelated" })
        assertEquals(playlistId, destination.playlists().single().id)
        assertEquals(2, backups.listFiles()!!.size)
        // Exporting the destination proves that the canonical database representation can be exported again.
        assertEquals(Migration.preview(exported).favorites + 1, Migration.preview(Migration.export(destination)).favorites)
        proof("migration-roundtrip-verification.json", "privateDatabasesOnly", "databaseExportAndImport", "bothConflictPolicies", "unrelatedRowsPreserved", "approvalsAndSecretsRemoved")
    }

    @Test fun malformedInputBackupFailureAndSqlFailureLeaveOriginalDatabaseIntact() = isolated { original, destination, backups ->
        val imported = media("favorite", "Imported")
        original.favorite(imported, true); original.saveHistory(media("history"), "episode", 1000, 5000)
        destination.favorite(media("favorite", "Local"), true)
        val exported = Migration.export(original)
        val invalid = JSONObject(exported).apply { getJSONArray("history").put(JSONObject().put("id", "malformed")) }
        assertTrue(runCatching { Migration.apply(destination, backups, invalid.toString(), true) }.isFailure)
        assertFalse(backups.exists()); assertEquals("Local", destination.favorites().single().title)

        // A genuine SQLite abort occurs AFTER the favorite replacement; the write transaction must undo it.
        destination.writableDatabase.execSQL("CREATE TRIGGER owned_abort BEFORE INSERT ON history BEGIN SELECT RAISE(ABORT,'owned migration abort'); END")
        assertTrue(runCatching { Migration.apply(destination, backups, exported, true) }.isFailure)
        assertEquals("Local", destination.favorites().single().title); assertTrue(destination.history().isEmpty())
        assertEquals(1, backups.listFiles()!!.size)
        destination.writableDatabase.execSQL("DROP TRIGGER owned_abort")
        val occupied = File(backups, "not-a-directory").apply { writeText("Owned") }
        assertTrue(runCatching { Migration.apply(destination, occupied, exported, true) }.isFailure)
        assertEquals("Local", destination.favorites().single().title); assertTrue(destination.history().isEmpty())
        proof("migration-rollback-verification.json", "privateDatabasesOnly", "invalidTrailingRowRejectedBeforeBackup", "sqliteAbortRollsBackEarlierWrites", "backupFailureDoesNotMutate")
    }

    @Test fun successfulMigrationCanBeUndoneAfterReopeningWithoutRemovingLaterUnrelatedRecords() = isolated { original, destination, backups ->
        original.favorite(media("favorite", "Imported"), true)
        original.saveHistory(media("history"), "episode", 1000, 5000)
        original.rememberSearch("Imported search")
        original.createPlaylist("Shared")
        val raw = Source("owned-dynamic", "Local", "csp_Owned", 3, spider = "https://example.org/owned.jar")
        val approved = raw.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = 100, webParseApproved = true)
        original.saveSources(listOf(raw.copy(name = "Imported")))
        destination.saveSources(listOf(approved))
        destination.favorite(media("favorite", "Local"), true)
        val localPlaylist = destination.createPlaylist("shared")
        destination.rememberSearch("Local search")
        Migration.apply(destination, backups, Migration.export(original), true)
        destination.favorite(media("later", "Later unrelated"), true)
        destination.rememberSearch("Later search")
        val token = MigrationUndo.preview(destination)!!.token
        destination.close()
        LibraryStore(context, destination.databaseName).use { reopened ->
            assertEquals(token, MigrationUndo.preview(reopened)!!.token)
            MigrationUndo.restore(reopened, token)
            assertEquals("Local", reopened.favorites().single { it.id == "favorite" }.title)
            assertEquals("Later unrelated", reopened.favorites().single { it.id == "later" }.title)
            assertTrue(reopened.history().isEmpty())
            assertEquals(setOf("Local search", "Later search"), reopened.searches().toSet())
            assertEquals(localPlaylist, reopened.playlists().single().id)
            val restored = reopened.source(raw.id)!!
            assertEquals("Local", restored.name); assertEquals(raw.spider, restored.spider)
            assertFalse(restored.enabled); assertFalse(restored.runtimeApproved); assertFalse(restored.webParseApproved)
            assertFalse(MigrationUndo.available(reopened))
        }
        proof("migration-undo-roundtrip.json", "privateDatabasesOnly", "persistsAcrossReopen", "onlyMigrationChangesUndone", "laterUnrelatedRecordsPreserved", "sourceApprovalNotRestored")
    }

    @Test fun undoPreservesLaterEditsAndWholeConflictingPlaylistGroupOnlyAfterExplicitChoice() = isolated { original, destination, backups ->
        original.favorite(media("favorite", "Imported"), true); original.saveHistory(media("history"), "episode", 1000, 5000)
        original.createPlaylist("Shared"); destination.createPlaylist("shared")
        destination.favorite(media("favorite", "Local"), true)
        Migration.apply(destination, backups, Migration.export(original), true)
        destination.favorite(media("favorite", "Later edit"), true)
        destination.updatePlaylist(destination.playlists().single(), name = "Later playlist edit")
        val preview = MigrationUndo.preview(destination)!!
        assertEquals(3, preview.conflicts); assertEquals(1, preview.restorable)
        assertTrue(runCatching { MigrationUndo.restore(destination, preview.token) }.isFailure)
        assertEquals(1, destination.history().size); assertTrue(MigrationUndo.available(destination))
        MigrationUndo.restore(destination, preview.token, keepConflicts = true)
        assertEquals("Later edit", destination.favorites().single().title)
        assertEquals("Later playlist edit", destination.playlists().single().name)
        assertTrue(destination.history().isEmpty()); assertFalse(MigrationUndo.available(destination))
        proof("migration-undo-conflicts.json", "privateDatabasesOnly", "defaultRejectsConflicts", "explicitKeepLaterEdits", "playlistGroupPreserved", "otherMigrationChangesUndone")
    }

    @Test fun undoRejectsStalePreviewAndSqlFailureRollsBackWithoutConsumingUndo() = isolated { original, destination, backups ->
        original.favorite(media("favorite", "Imported"), true); original.saveHistory(media("history"), "episode", 1000, 5000)
        destination.favorite(media("favorite", "Local"), true)
        val exported = Migration.export(original)
        Migration.apply(destination, backups, exported, true)
        val old = MigrationUndo.preview(destination)!!
        destination.writableDatabase.execSQL("CREATE TRIGGER owned_import_abort BEFORE INSERT ON history BEGIN SELECT RAISE(ABORT,'owned import abort'); END")
        assertTrue(runCatching { Migration.apply(destination, backups, exported, true) }.isFailure)
        assertEquals(old.token, MigrationUndo.preview(destination)!!.token)
        destination.writableDatabase.execSQL("DROP TRIGGER owned_import_abort")
        destination.favorite(media("favorite", "Before second migration"), true)
        Migration.apply(destination, backups, exported, true)
        val current = MigrationUndo.preview(destination)!!
        assertNotEquals(old.token, current.token)
        assertTrue(runCatching { MigrationUndo.restore(destination, old.token) }.isFailure)
        destination.writableDatabase.execSQL("CREATE TRIGGER owned_undo_abort BEFORE INSERT ON favorites BEGIN SELECT RAISE(ABORT,'owned undo abort'); END")
        assertTrue(runCatching { MigrationUndo.restore(destination, current.token) }.isFailure)
        assertEquals("Imported", destination.favorites().single().title)
        assertEquals(current.token, MigrationUndo.preview(destination)!!.token)
        destination.writableDatabase.execSQL("DROP TRIGGER owned_undo_abort")
        MigrationUndo.restore(destination, current.token)
        assertEquals("Before second migration", destination.favorites().single().title)
        proof("migration-undo-rollback.json", "privateDatabasesOnly", "failedImportKeepsPreviousUndo", "stalePreviewRejected", "undoSqlFailureAtomic", "retrySucceeds")
    }

    @Test fun databaseVersionNineUpgradesWithoutDroppingExistingMigrationData() = isolated { _, destination, _ ->
        destination.favorite(media("favorite", "Local"), true)
        val playlist = destination.createPlaylist("Owned local")
        destination.prepareLegacySchema(9)
        destination.close()
        LibraryStore(context, destination.databaseName).use { reopened ->
            assertEquals(13, reopened.readableDatabase.version)
            assertEquals("Local", reopened.favorites().single().title)
            assertEquals(playlist, reopened.playlists().single().id)
            assertFalse(MigrationUndo.available(reopened))
        }
        proof("migration-undo-upgrade.json", "privateDatabasesOnly", "versionNineToTwelve", "existingFavoritesAndPlaylistsPreserved")
    }

    @Test fun unchangedImportKeepsUndoAndCorruptedJournalCannotExposePrivateContentOrMutateData() = isolated { original, destination, backups ->
        original.favorite(media("favorite", "Imported"), true)
        destination.favorite(media("favorite", "Local"), true)
        val exported = Migration.export(original)
        Migration.apply(destination, backups, exported, true)
        val preview = MigrationUndo.preview(destination)!!
        val message = Migration.apply(destination, backups, exported, true)
        assertTrue(message.contains("没有资料变更"))
        assertEquals(preview.token, MigrationUndo.preview(destination)!!.token)
        assertEquals(1, backups.listFiles()!!.size)
        destination.writableDatabase.execSQL("UPDATE migration_undo SET payload=? WHERE id=1", arrayOf("{OWNED_PRIVATE_MARKER"))
        val failure = runCatching { MigrationUndo.preview(destination) }.exceptionOrNull()!!
        assertFalse(failure.message.orEmpty().contains("OWNED_PRIVATE_MARKER"))
        assertTrue(runCatching { MigrationUndo.restore(destination, preview.token) }.isFailure)
        assertEquals("Imported", destination.favorites().single().title)
        assertTrue(MigrationUndo.available(destination))
        proof("migration-undo-noop-corrupt.json", "privateDatabasesOnly", "unchangedImportKeepsPreviousUndo", "unusedBackupRemoved", "corruptJournalDoesNotMutate", "privateErrorContentNotExposed")
    }

    private fun proof(name: String, vararg fields: String) {
        val data = JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis())
        fields.forEach { data.put(it, true) }
        File(context.filesDir, name).writeText(data.toString(2))
    }
}
