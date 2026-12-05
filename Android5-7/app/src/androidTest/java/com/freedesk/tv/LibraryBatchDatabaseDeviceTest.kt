package com.freedesk.tv

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LibraryBatchDatabaseDeviceTest {
    private enum class Table(val sqlName: String, val insertSql: String) {
        FAVORITES("favorites", "INSERT INTO favorites(id,payload,updated) VALUES(?,?,1)"),
        HISTORY("history", "INSERT INTO history(id,payload,episode,position,duration,updated) VALUES(?,?,'1',42,9000,1)")
    }

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun withOwnedStore(block: (LibraryStore) -> Unit) {
        val target = context
        val name = "owned-batch-delete-${UUID.randomUUID()}.db"
        check(!target.getDatabasePath(name).exists())
        try {
            LibraryStore(target, name).use(block)
        } finally {
            if (target.getDatabasePath(name).exists()) check(target.deleteDatabase(name))
        }
    }

    private fun seed(db: SQLiteDatabase, table: Table, rows: Map<String, String>) {
        db.beginTransaction()
        try {
            db.compileStatement(table.insertSql).use { statement ->
                for ((id, payload) in rows) {
                    statement.bindString(1, id)
                    statement.bindString(2, payload)
                    statement.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun idsIn(db: SQLiteDatabase, table: Table): Set<String> =
        db.rawQuery("SELECT id FROM ${table.sqlName}", null).use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    private fun payloads(ids: List<String>): Map<String, String> =
        ids.associateWith { id -> Media(id, "owned-batch-source", id, "本地条目 $id").json().toString() }

    @Test fun recencyIndexMigrationKeepsOrderingAndFullRecords() = withOwnedStore { store ->
        val ids = List(240) { "recency-$it" }
        val fixture = payloads(ids)
        val indexes = listOf("favorites_updated_desc", "history_updated_desc")
        fun presentIndexes(db: SQLiteDatabase): Set<String> =
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='index' AND name IN (?,?)", indexes.toTypedArray()).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        val oldDb = store.writableDatabase
        assertEquals(indexes.toSet(), presentIndexes(oldDb))
        seed(oldDb, Table.FAVORITES, fixture)
        seed(oldDb, Table.HISTORY, fixture)
        // Model a database written by schema 14 with identical row contents.
        indexes.forEach { oldDb.execSQL("DROP INDEX $it") }
        oldDb.version = 14
        assertTrue(presentIndexes(oldDb).isEmpty())
        store.close()
        LibraryStore(context, store.databaseName).use { reopened ->
            val db = reopened.writableDatabase
            assertEquals(15, db.version)
            assertEquals(indexes.toSet(), presentIndexes(db))
            val favorites = fixture.values.map { Media.from(JSONObject(it)) }
            assertEquals(favorites, reopened.favorites())
            assertEquals(favorites.take(200).map { History(it, "1", 42, 9000, 1) }, reopened.history())
            val updated = favorites.last().copy(title = "更新后的条目")
            reopened.favorite(updated, true)
            reopened.saveHistory(updated, "1", 84, 0)
            assertEquals(listOf(updated) + favorites.dropLast(1), reopened.favorites())
            assertEquals(updated, reopened.history().first().media)
            assertEquals(9000L, reopened.history().first().duration)
            assertEquals(listOf(updated.id) + ids.take(199), reopened.history().map { it.media.id })
        }
    }

    @Test fun measureRecencyReadsWithLongEpisodeLists() = withOwnedStore { store ->
        assertEquals("com.freedesk.tv.performance748", context.packageName)
        val db = store.writableDatabase
        val episodes = List(100) { Episode("第${it + 1}集", "content://owned.invalid/episode/${it + 1}") }
        val records = (1..3200).associate { index ->
            val id = "owned-recency-$index"
            id to Media(id, "local", id, "长剧集样本 $index", lines = listOf(PlayLine("本地", episodes))).json().toString()
        }
        val samples = JSONArray()
        for (table in Table.entries) {
            val name = table.sqlName
            val index = "${name}_updated_desc"
            seed(db, table, records)
            db.execSQL("UPDATE $name SET updated = (rowid * 71) % 503")
            val projected = if (table == Table.HISTORY) "payload,episode,position,duration,updated,line" else "payload"
            val limit = if (table == Table.HISTORY) " LIMIT 200" else ""
            val baseline = "SELECT $projected FROM $name ORDER BY updated DESC$limit"
            val indexed = "SELECT $projected FROM $name ORDER BY updated DESC, rowid ASC$limit"
            db.execSQL("DROP INDEX $index")
            val expected = db.rawQuery(baseline, null).use { c -> buildList {
                while (c.moveToNext()) add(c.getString(0))
            } }
            for (indexedRead in List(3) { listOf(false, true, true, false) }.flatten()) {
                if (indexedRead) db.execSQL("CREATE INDEX IF NOT EXISTS $index ON $name(updated DESC)")
                else db.execSQL("DROP INDEX IF EXISTS $index")
                val sql = if (indexedRead) indexed else baseline
                val indexPresent = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='index' AND name=?", arrayOf(index))
                    .use { it.moveToFirst() }
                assertEquals(indexedRead, indexPresent)
                val begin = SystemClock.elapsedRealtimeNanos()
                val cpuStart = Debug.threadCpuTimeNanos()
                val payloads = db.rawQuery(sql, null).use { c -> buildList {
                    while (c.moveToNext()) add(c.getString(0))
                } }
                val cpu = Debug.threadCpuTimeNanos() - cpuStart
                val elapsed = SystemClock.elapsedRealtimeNanos() - begin
                assertEquals(expected, payloads)
                samples.put(JSONObject().put("table", name).put("indexed", indexedRead)
                    .put("rows", payloads.size).put("indexPresent", indexPresent).put("cpuNs", cpu).put("elapsedNs", elapsed))
            }
        }
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.sendStatus(0, Bundle().apply { putString("ownedRecencySamples", samples.toString()) })
    }

    @Test
    fun bulkDeletionIsAtomicIsolatedAndRevisionAware() = withOwnedStore { store ->
        val db = store.writableDatabase
        val ids = List(2400) { if (it == 500) "owned'\" OR 1=1 --" else "owned-${it.toString().padStart(4, '0')}" }
        val keep = "owned-retained"
        val fixture = payloads(ids + keep)
        val commands = ids + listOf(ids[500], ids.first(), "owned-absent")
        val version = store.personalDataChanges.value
        seed(db, Table.FAVORITES, fixture)
        seed(db, Table.HISTORY, fixture)

        fun remove(table: Table, inputs: List<String>) = when (table) {
            Table.FAVORITES -> store.deleteFavorites(inputs)
            Table.HISTORY -> store.deleteHistories(inputs)
        }
        for (table in Table.entries) {
            val previous = store.personalDataChanges.value
            remove(table, emptyList())
            remove(table, listOf("owned-absent", "owned-absent", "'"))
            assertEquals(previous, store.personalDataChanges.value)

            // The failure can fire only after the first requested row was removed. RAISE(ABORT)
            // unwinds its own statement; the store transaction must also undo earlier statements.
            db.execSQL("""
                CREATE TRIGGER owned_late_abort BEFORE DELETE ON ${table.sqlName}
                WHEN OLD.id = 'owned-2100' AND NOT EXISTS
                    (SELECT 1 FROM ${table.sqlName} WHERE id = 'owned-0000')
                BEGIN SELECT RAISE(ABORT, 'owned late batch abort'); END
            """.trimIndent())
            try {
                remove(table, commands)
                fail("Late SQLite trigger did not fire for ${table.sqlName}")
            } catch (failure: SQLiteException) {
                assertTrue(failure.toString(), failure.message.orEmpty().contains("owned late batch abort"))
            } finally {
                db.execSQL("DROP TRIGGER owned_late_abort")
            }
            assertEquals(previous, store.personalDataChanges.value)
            assertEquals(fixture.keys, idsIn(db, table))
            val other = if (table == Table.FAVORITES) Table.HISTORY else Table.FAVORITES
            val untouched = if (table == Table.FAVORITES) fixture.keys else setOf(keep)
            assertEquals(untouched, idsIn(db, other))
            remove(table, commands)
            assertEquals(setOf(keep), idsIn(db, table))
            assertEquals(untouched, idsIn(db, other))
            val expected = if (table == Table.FAVORITES) previous.copy(favorites = previous.favorites + 1)
                           else previous.copy(history = previous.history + 1)
            assertEquals(expected, store.personalDataChanges.value)
            remove(table, commands)
            assertEquals(expected, store.personalDataChanges.value)
        }
        assertEquals(version.copy(favorites = version.favorites + 1, history = version.history + 1),
            store.personalDataChanges.value)
    }

    @Suppress("DEPRECATION")
    @Test
    fun measurePublicDeleteFavoritesOnFixedRows() = withOwnedStore { store ->
        val device = context
        val report = device.filesDir.resolve("owned-library-batch-delete.json")
        if (report.exists()) check(report.delete())
        val db = store.writableDatabase
        val ids = List(2400) { "owned-${it.toString().padStart(4, '0')}" }
        val fixture = payloads(ids)
        val samples = JSONArray()
        val warmups = 3
        val measurements = 5
        repeat(warmups + measurements) { index ->
            seed(db, Table.FAVORITES, fixture)
            assertEquals(fixture.keys, idsIn(db, Table.FAVORITES))
            val before = store.personalDataChanges.value
            val startElapsed = SystemClock.elapsedRealtimeNanos()
            val startCpu = Debug.threadCpuTimeNanos()
            store.deleteFavorites(ids)
            val cpu = Debug.threadCpuTimeNanos() - startCpu
            val elapsed = SystemClock.elapsedRealtimeNanos() - startElapsed
            assertTrue(cpu > 0 && elapsed > 0)
            assertTrue(idsIn(db, Table.FAVORITES).isEmpty())
            assertEquals(before.copy(favorites = before.favorites + 1), store.personalDataChanges.value)
            if (index >= warmups) {
                samples.put(JSONObject().put("index", index - warmups).put("cpuNs", cpu)
                    .put("elapsedNs", elapsed).put("cpuNsPerRow", cpu.toDouble() / ids.size)
                    .put("elapsedNsPerRow", elapsed.toDouble() / ids.size))
            }
        }
        val info = device.packageManager.getPackageInfo(device.packageName, 0)
        report.writeText(JSONObject().put("targetPackage", device.packageName)
            .put("versionName", info.versionName).put("versionCode", info.versionCode)
            .put("method", "LibraryStore.deleteFavorites").put("rows", ids.size)
            .put("warmupCount", warmups).put("samples", samples).toString(2))
    }
}
