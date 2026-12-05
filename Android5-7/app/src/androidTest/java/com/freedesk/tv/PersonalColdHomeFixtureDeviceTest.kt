package com.freedesk.tv

import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PersonalColdHomeFixtureDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as FreedeskApplication
    private val count get() = InstrumentationRegistry.getArguments().getString("ownedFavorites")!!.toInt()
        .also { require(it == 100 || it == 3200) }

    private fun item(history: Boolean, index: Int): Media {
        val key = (if (history) "owned-cold-history-" else "owned-cold-favorite-") + index
        return Media(key, "local", key, (if (history) "自有续播样本 " else "自有冷启收藏 ") + index,
            lines = listOf(PlayLine("本地", listOf(Episode("自有单集", "content://owned.invalid/$key")))))
    }

    private fun verifyDatabaseSchemaIfRequested() {
        val expected = InstrumentationRegistry.getArguments().getString("expectedDatabaseSchema")?.toInt() ?: return
        require(expected == 14 || expected == 15)
        val db = app.library.readableDatabase
        assertEquals(expected, db.version)
        val indexes = db.rawQuery("SELECT name FROM sqlite_master WHERE type='index' AND name IN ('favorites_updated_desc','history_updated_desc') ORDER BY name", null)
            .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        if (expected == 14) assertTrue(indexes.isEmpty())
        else assertEquals(listOf("favorites_updated_desc", "history_updated_desc"), indexes)
        assertTrue(app.getSharedPreferences("home", 0).getBoolean("showHistory", false))
        inst.sendStatus(0, Bundle().apply { putString("verifiedPersonalSchema", "$expected,${indexes.size}") })
    }

    @Test fun prepareOwnedSqliteFixture() {
        assertEquals("com.freedesk.tv.performance748", app.packageName)
        val favorites = count
        val db = app.library.writableDatabase
        db.beginTransaction()
        try {
            for ((table, prefix, rows) in listOf(Triple("favorites", "owned-cold-favorite-", favorites),
                    Triple("history", "owned-cold-history-", 100))) {
                db.rawQuery("SELECT COUNT(*) FROM $table WHERE id NOT LIKE ?", arrayOf("$prefix%")).use {
                    assertTrue(it.moveToFirst()); assertEquals("Only a newly installed benchmark library may be seeded", 0, it.getInt(0))
                }
                db.delete(table, "id LIKE ?", arrayOf("$prefix%"))
                val history = table == "history"
                val command = if (history)
                    "INSERT INTO history(id,payload,updated,episode,position,duration,line) VALUES(?,?,?,'自有单集',10000,120000,'本地')"
                else "INSERT INTO favorites(id,payload,updated) VALUES(?,?,?)"
                db.compileStatement(command).use { insert ->
                    repeat(rows) { index ->
                        val media = item(history, index)
                        insert.bindString(1, media.id); insert.bindString(2, media.json().toString())
                        insert.bindLong(3, (rows - index).toLong()); insert.executeInsert()
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        assertTrue(app.getSharedPreferences("home", 0).edit().putBoolean("showHistory", true).commit())
        assertEquals(List(favorites) { item(false, it) }, app.library.favorites())
        assertEquals(List(100) { item(true, it) }, app.library.history().map { it.media })
        verifyDatabaseSchemaIfRequested()
        inst.sendStatus(0, Bundle().apply { putString("seededPersonalRows", "$favorites,100") })
    }

    @Test fun completeFavoritesAndHistoryReachActivityModel() {
        assertEquals("com.freedesk.tv.performance748", app.packageName)
        val favorites = count
        val activity = inst.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            lateinit var model: AppModel
            inst.runOnMainSync { model = ViewModelProvider(activity)[AppModel::class.java]; model.page("我的") }
            val state = runBlocking { withTimeout(15_000) { model.state.first { it.history.size == 100 && it.favorites.size == favorites } } }
            assertEquals(List(favorites) { item(false, it) }, state.favorites)
            assertEquals(List(100) { item(true, it) }, state.history.map { it.media })
            assertTrue(state.history.all { it.episode == "自有单集" && it.position == 10_000L && it.duration == 120_000L && it.line == "本地" })
            verifyDatabaseSchemaIfRequested()
            inst.sendStatus(0, Bundle().apply { putString("verifiedFullPersonalRows", "$favorites,100") })
        } finally { inst.runOnMainSync { activity.finish() } }
    }
}
