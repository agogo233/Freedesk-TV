package com.freedesk.tv

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A private SQLite view pauses only the favorites read; the production model still uses its normal queries. */
@SdkSuppress(minSdkVersion = 30)
class HomeStartupHistoryDeviceTest {
    @Test fun startupPublishesResumeBeforeFavoritesAndWaitsForMusic() = runBlocking {
        checkStartup(withHistory = true, concurrentCommit = false)
        checkStartup(withHistory = false, concurrentCommit = false)
    }

    @Test fun commitDuringStartupSupersedesPartialDataAndLaterRefreshKeepsOtherLists() = runBlocking {
        for (requestRefresh in listOf(false, true)) {
            checkStartup(withHistory = true, concurrentCommit = true, requestRefresh = requestRefresh)
        }
    }

    private suspend fun checkStartup(withHistory: Boolean, concurrentCommit: Boolean, requestRefresh: Boolean = false) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FreedeskApplication
        val name = "owned-home-start-${UUID.randomUUID()}"
        val library = LibraryStore(app, "$name.db")
        val owner = ViewModelStore()
        val favorite = Media("favorite", "local", "favorite", "初始收藏")
        val resume = Media("resume", "local", "resume", "初始观看")
        val song = Media("song", "local", "song", "样本音乐", domain = "music")
        val blockingReads = if (concurrentCommit) 2 else 1
        val entered = List(blockingReads) { CountDownLatch(1) }
        val release = List(blockingReads) { CountDownLatch(1) }
        val reads = AtomicInteger()
        var modelJob: Job? = null
        try {
            if (withHistory) library.saveHistory(resume, "测试集", 1_000L, 10_000L)
            library.favorite(favorite, true)
            library.rememberSearch("初始搜索")
            library.saveMusic(listOf(song))
            val db = library.writableDatabase
            assertTrue(db.isWriteAheadLoggingEnabled)
            db.setCustomScalarFunction("owned_favorite_payload") { payload ->
                val index = reads.getAndIncrement()
                if (index in entered.indices) {
                    entered[index].countDown()
                    check(release[index].await(15, TimeUnit.SECONDS)) { "Favorites read $index was never released" }
                }
                payload
            }
            db.execSQL("ALTER TABLE favorites RENAME TO owned_favorites")
            db.execSQL("CREATE VIEW favorites AS SELECT id, owned_favorite_payload(payload) AS payload, updated FROM owned_favorites")
            val model = withContext(Dispatchers.Main) {
                AppModel(app, library, app.getSharedPreferences(name, 0), app.getSharedPreferences("$name-vod", 0))
                    .also { owner.put("owned", it); modelJob = it.viewModelScope.coroutineContext[Job] }
            }
            assertTrue("Favorite query started", entered.first().await(8, TimeUnit.SECONDS))
            val preview = if (withHistory) withTimeout(8_000) { model.state.first { it.history.isNotEmpty() } }
                else model.state.value
            if (withHistory) assertEquals(1_000L, preview.history.single().position) else assertTrue(preview.history.isEmpty())
            assertTrue(preview.favorites.isEmpty() && preview.searches.isEmpty() && preview.music.isEmpty())

            if (concurrentCommit) {
                db.beginTransactionNonExclusive()
                try {
                    db.execSQL("UPDATE owned_favorites SET payload=?", arrayOf(favorite.copy(title = "更新收藏").json().toString()))
                    db.execSQL("UPDATE history SET position=7000")
                    db.execSQL("UPDATE search SET term='更新搜索'")
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                library.invalidatePersonalData()
                if (requestRefresh) withContext(Dispatchers.Main) { model.refreshPersonal() }
                release.first().countDown()
                assertTrue("Read restarted after the commit", entered.last().await(8, TimeUnit.SECONDS))
                val pending = model.state.value
                assertSame(preview.history, pending.history)
                assertTrue(pending.favorites.isEmpty() && pending.searches.isEmpty() && pending.music.isEmpty())
            }
            release.last().countDown()
            val full = withTimeout(8_000) { model.state.first { it.music.size == 1 } }
            assertEquals(song.id, full.music.single().id)
            assertEquals(if (concurrentCommit) "更新收藏" else favorite.title, full.favorites.single().title)
            assertEquals(if (concurrentCommit) "更新搜索" else "初始搜索", full.searches.single())
            if (withHistory) {
                assertEquals(if (concurrentCommit) 7_000L else 1_000L, full.history.single().position)
                if (!concurrentCommit) assertSame(preview.history, full.history)
            } else assertTrue(full.history.isEmpty())

            library.rememberSearch("稍后追加")
            withContext(Dispatchers.Main) { model.refreshPersonal() }
            val later = withTimeout(8_000) { model.state.first { "稍后追加" in it.searches } }
            assertSame(full.favorites, later.favorites)
            assertSame(full.history, later.history)
            assertEquals("Search-only refresh must not reread favorites", blockingReads, reads.get())
        } finally {
            release.forEach { it.countDown() }
            withContext(Dispatchers.Main) { owner.clear() }
            modelJob?.join()
            library.close()
            app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name)
            app.deleteSharedPreferences("$name-vod")
        }
    }
}
