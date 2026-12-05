package com.freedesk.tv

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

/** Isolated database/preferences: never modifies the user's library or sources. */
class NavigationRefreshDeviceTest {
    @Test fun pagingContinuesBeforeCategoriesAndCompletesBeforeHealthWrite() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FreedeskApplication
        val name = "catalog-health-" + java.util.UUID.randomUUID()
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val owner = ViewModelStore()
        val releaseCategories = java.util.concurrent.CountDownLatch(1)
        val categoriesRequested = java.util.concurrent.CountDownLatch(1)
        val releasePage = java.util.concurrent.CountDownLatch(1)
        val pageRequested = java.util.concurrent.CountDownLatch(1)
        val locked = java.util.concurrent.CountDownLatch(1)
        val releaseWriter = java.util.concurrent.CountDownLatch(1)
        val holdingWriter = java.util.concurrent.atomic.AtomicBoolean()
        var writer: Thread? = null
        suspend fun until(check: () -> Boolean) = withTimeout(8_000) { while (!check()) delay(20) }
        try {
            OwnedMediaHttpServer { request ->
                if (request.path.contains("ac=list")) {
                    categoriesRequested.countDown()
                    check(releaseCategories.await(18, java.util.concurrent.TimeUnit.SECONDS))
                    return@OwnedMediaHttpServer OwnedMediaHttpServer.Reply(
                        """{"class":[{"type_id":"owned","type_name":"Owned category"}],"list":[],"page":1,"pagecount":1}""".toByteArray())
                }
                val secondPage = request.path.contains("pg=2")
                if (secondPage) {
                    pageRequested.countDown()
                    check(releasePage.await(18, java.util.concurrent.TimeUnit.SECONDS))
                }
                val items = org.json.JSONArray()
                for (index in if (secondPage) 21..100 else 1..20) {
                    items.put(org.json.JSONObject().put("vod_id", "$index").put("vod_name", "Owned $index"))
                }
                val body = org.json.JSONObject().put("list", items).put("page", if (secondPage) 2 else 1).put("pagecount", 2)
                OwnedMediaHttpServer.Reply(body.toString().toByteArray())
            }.use { server ->
                val source = Source(name, "Owned health fixture", server.url + "/cms", 1, origin = name)
                library.saveSources(listOf(source))
                assertTrue(prefs.edit().putString("origin", name).putStringSet("enabled_origins", setOf(name)).commit())
                lateinit var model: AppModel
                withContext(Dispatchers.Main) { model = AppModel(app, library, prefs, vod); owner.put("owned", model) }
                until { model.state.value.sources.singleOrNull()?.id == name }
                writer = kotlin.concurrent.thread(isDaemon = true, name = "owned-health-writer") {
                    val db = library.writableDatabase
                    db.beginTransaction()
                    try {
                        holdingWriter.set(true)
                        locked.countDown()
                        releaseWriter.await(25, java.util.concurrent.TimeUnit.SECONDS)
                    } finally {
                        holdingWriter.set(false)
                        db.endTransaction()
                    }
                }
                try {
                    assertTrue(locked.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    withContext(Dispatchers.Main) { model.page("影视"); model.browse(source) }
                    until { model.state.value.items.size == 20 && categoriesRequested.count == 0L && pageRequested.count == 0L }
                    assertTrue(holdingWriter.get())
                    assertTrue(model.state.value.categories.isEmpty())
                    val firstPage = model.state.value.items
                    releasePage.countDown()
                    until { model.state.value.items.size == 100 }
                    assertTrue(model.state.value.categories.isEmpty())
                    assertTrue(holdingWriter.get())
                    assertEquals(firstPage, model.state.value.items.take(20))
                    assertEquals(source.checkedAt, model.state.value.sources.single().checkedAt)
                    val fullPage = model.state.value.items
                    releaseCategories.countDown()
                    until { model.state.value.categories.singleOrNull()?.id == "owned" }
                    assertEquals(fullPage, model.state.value.items)
                    assertEquals(2, model.state.value.pageNumber)
                    assertEquals(3, model.state.value.catalogNextPage)
                    releaseWriter.countDown()
                    until { !model.state.value.busy && model.state.value.sources.single().checkedAt > source.checkedAt }
                    assertEquals(100, model.state.value.items.size)
                } finally {
                    releaseCategories.countDown()
                    releasePage.countDown()
                    releaseWriter.countDown()
                }
            }
        } finally {
            writer?.join(5_000)
            withContext(Dispatchers.Main) { owner.clear() }
            library.close(); app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name); app.deleteSharedPreferences("$name-vod")
        }
    }

    @Test fun twoRapidFavoriteActionsPreserveTheOriginalSelection() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FreedeskApplication
        val name = "favorite-race-" + java.util.UUID.randomUUID()
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val owner = ViewModelStore()
        val media = Media(name, "local", name, "Owned favorite race")
        try {
            lateinit var model: AppModel
            withContext(Dispatchers.Main) { model = AppModel(app, library, prefs, vod); owner.put("owned", model) }
            suspend fun drain() = withTimeout(5000) {
                do {
                    val pending = model.viewModelScope.coroutineContext[Job]!!.children.toList()
                    pending.joinAll()
                } while (model.viewModelScope.coroutineContext[Job]!!.children.any())
            }
            drain()
            withContext(Dispatchers.Main) { model.favorite(media); model.favorite(media) }
            drain()
            assertTrue("Two toggle actions must restore the unselected state", library.favorites().isEmpty())
            assertTrue(model.state.value.favorites.isEmpty())
            withContext(Dispatchers.Main) { model.favorite(media) }
            drain()
            assertEquals(media.id, model.state.value.favorites.single().id)
            withContext(Dispatchers.Main) { model.favorite(media); model.favorite(media) }
            drain()
            assertEquals(media.id, library.favorites().single().id)
            assertEquals(media.id, model.state.value.favorites.single().id)
        } finally {
            withContext(Dispatchers.Main) { owner.clear() }
            library.close(); app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name); app.deleteSharedPreferences("$name-vod")
        }
    }
    @Test fun batchHistoryFailureRollsBackAllRowsAndDoesNotPublishARevision() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FreedeskApplication
        val name = "owned-batch-rollback-${java.util.UUID.randomUUID()}.db"
        try {
            LibraryStore(app, name).use { store ->
                val first = Media("owned-first", "local", "first", "自有记录一")
                val blocked = first.copy(id = "owned-failure", title = "自有记录二")
                listOf(first, blocked).forEach { store.saveHistory(it, "自有影片", 1200, 120_000) }
                val revision = store.personalDataChanges.value
                store.writableDatabase.execSQL("""
                    CREATE TRIGGER owned_reject_one BEFORE DELETE ON history
                    WHEN OLD.id = 'owned-failure' BEGIN SELECT RAISE(ABORT, 'owned delete failure'); END
                """.trimIndent())
                assertThrows(android.database.sqlite.SQLiteException::class.java) { store.deleteHistories(listOf(first.id, blocked.id)) }
                assertEquals(setOf(first.id, blocked.id), store.history().map { it.media.id }.toSet())
                assertEquals(revision, store.personalDataChanges.value)
                store.writableDatabase.execSQL("DROP TRIGGER owned_reject_one")
                store.deleteHistories(listOf(first.id, blocked.id, first.id))
                assertTrue(store.history().isEmpty())
                val deleted = revision.copy(history = revision.history + 1)
                assertEquals(deleted, store.personalDataChanges.value)
                store.deleteHistories(listOf(first.id, blocked.id))
                assertEquals(deleted, store.personalDataChanges.value)
            }
        } finally {
            app.deleteDatabase(name)
        }
    }
    @Test fun twoRepositoriesKeepHundredItemReturnCacheAndRejectChangedConfiguration() = repositoryMatrix(false)
    @Test fun renderedSidebarRestoresBothHundredItemRepositoriesTenTimes() = repositoryMatrix(true)
    @Test fun storagePageRefreshesOwnedCacheFileAfterReentry() = repositoryMatrix(true, true)

    @Test fun personalRefreshKeepsUnchangedCollectionsAcrossSingleTableWrites() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val scoped = InstrumentationRegistry.getArguments().getString("expectScopedRefresh") != "false"
        val app = instrumentation.targetContext.applicationContext as FreedeskApplication
        val name = "owned-personal-refresh-${java.util.UUID.randomUUID()}"
        val owner = ViewModelStore()
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val playbackPrefs = app.getSharedPreferences("$name-playback", 0)
        val media = (1..400).map { index -> Media("owned-$index", "local", "$index", "自有影片 $index",
            lines = listOf(PlayLine("本地", listOf(Episode("第1集", "content://owned/$index"))))) }
        val resume = media.first()
        try {
            media.forEach { library.favorite(it, true) }
            media.take(200).forEach { library.saveHistory(it, "第1集", 1_000L, 120_000L, "本地") }
            repeat(20) { library.rememberSearch("初始搜索 $it") }
            val model = withContext(Dispatchers.Main) {
                AppModel(app, library, prefs, playbackPrefs).also { owner.put("owned", it) }
            }
            suspend fun drain() = withTimeout(10_000) {
                do {
                    model.viewModelScope.coroutineContext[Job]!!.children.toList().joinAll()
                } while (model.viewModelScope.coroutineContext[Job]!!.children.any())
            }
            drain()
            assertEquals(400, model.state.value.favorites.size)
            assertEquals(200, model.state.value.history.size)
            assertEquals(20, model.state.value.searches.size)
            val samples = arrayOf(mutableListOf<Long>(), mutableListOf<Long>(), mutableListOf<Long>())
            var unchangedReplacements = 0
            val mutations = 40
            repeat(mutations) { index ->
                val before = model.state.value
                val section = index % 3
                val position = 2_000L + index
                val favorite = resume.copy(id = "owned-new-$index")
                val query = "追加搜索 $index"
                when (section) {
                    0 -> library.saveHistory(resume, "第1集", position, 120_000L, "本地")
                    1 -> library.favorite(favorite, true)
                    else -> library.rememberSearch(query)
                }
                val start = android.os.SystemClock.elapsedRealtimeNanos()
                withContext(Dispatchers.Main) { model.refreshPersonal() }
                drain()
                val elapsed = android.os.SystemClock.elapsedRealtimeNanos() - start
                if (index >= 4) samples[section].add(elapsed)
                val after = model.state.value
                when (section) {
                    0 -> assertEquals(position, after.history.first { it.media.id == resume.id }.position)
                    1 -> assertTrue(after.favorites.any { it.id == favorite.id })
                    else -> assertTrue(query in after.searches)
                }
                for ((changed, replaced) in listOf(
                    (section == 0) to (before.history !== after.history),
                    (section == 1) to (before.favorites !== after.favorites),
                    (section == 2) to (before.searches !== after.searches),
                )) {
                    if (!changed && replaced) unchangedReplacements++
                    if (changed || scoped) assertEquals(changed, replaced)
                }
            }
            assertEquals(if (scoped) 0 else mutations * 2, unchangedReplacements)
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putInt("unaffectedListReplacements", unchangedReplacements)
                putString("historyRefreshNs", samples[0].joinToString(","))
                putString("favoriteRefreshNs", samples[1].joinToString(","))
                putString("searchRefreshNs", samples[2].joinToString(","))
            })
        } finally {
            withContext(Dispatchers.Main) { owner.clear() }
            library.close()
            app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name)
            app.deleteSharedPreferences("$name-playback")
        }
    }

    @Test fun sourceChangesReusePersonalAndMusicUntilTheirDataChanges() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as FreedeskApplication
        val name = "owned-library-refresh-" + java.util.UUID.randomUUID()
        val library = LibraryStore(app, "$name.db")
        val owner = ViewModelStore()
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val source = Source("owned-source", "自有来源", "https://example.invalid/cms", 1, origin = name)
        val songs = List(2000) { index -> Media("owned-song-$index", "local", "$index", "自有歌曲 $index", domain = "music") }
        val videos = List(100) { index -> Media("owned-video-$index", "local", "$index", "自有影片 $index") }
        try {
            library.saveMusic(songs)
            library.saveSources(listOf(source))
            videos.forEach { video ->
                library.favorite(video, true)
                library.saveHistory(video, "第一集", 1_000L, 10_000L)
            }
            repeat(20) { library.rememberSearch("自有搜索 $it") }
            val model = withContext(Dispatchers.Main) { AppModel(app, library, prefs, vod).also { owner.put("owned", it) } }
            val musicGeneration = AppModel::class.java.getDeclaredField("musicGeneration").apply { isAccessible = true }
            val personalGeneration = AppModel::class.java.getDeclaredField("personalGeneration").apply { isAccessible = true }
            suspend fun musicReads() = withContext(Dispatchers.Main) { musicGeneration.getLong(model) }
            suspend fun personalReads() = withContext(Dispatchers.Main) { personalGeneration.getLong(model) }
            suspend fun drain() = withTimeout(10_000) {
                do {
                    model.viewModelScope.coroutineContext[Job]!!.children.toList().joinAll()
                } while (model.viewModelScope.coroutineContext[Job]!!.children.any())
            }

            drain()
            assertEquals(songs.size, model.state.value.music.size)
            assertEquals(videos.size, model.state.value.favorites.size)
            assertEquals(videos.size, model.state.value.history.size)
            assertEquals(20, model.state.value.searches.size)
            val initialMusic = musicReads()
            val initialPersonal = personalReads()
            repeat(10) { index ->
                withContext(Dispatchers.Main) { model.toggle(model.state.value.sources.single()) }
                drain()
                assertEquals(index % 2 == 1, model.state.value.sources.single().enabled)
                assertEquals(songs.size, model.state.value.music.size)
            }
            val unchangedMusic = musicReads() - initialMusic
            val unchangedPersonal = personalReads() - initialPersonal
            val beforeMusicAdd = musicReads()
            val newSong = Media("owned-new", "local", "new", "新导入歌曲", domain = "music")
            library.saveMusic(listOf(newSong))
            withContext(Dispatchers.Main) { model.page("音乐") }
            drain()
            val changedMusic = musicReads() - beforeMusicAdd
            val beforePersonalAdd = personalReads()
            val newVideo = Media("owned-new-video", "local", "new-video", "新收藏影片")
            library.favorite(newVideo, true)
            library.saveHistory(newVideo, "第一集", 3_000L, 10_000L)
            library.rememberSearch("新搜索词")
            withContext(Dispatchers.Main) { model.refresh() }
            drain()
            val changedPersonal = personalReads() - beforePersonalAdd
            instrumentation.sendStatus(0, android.os.Bundle().apply {
                putInt("fixtureMusicCount", songs.size)
                putInt("fixtureHistoryCount", videos.size)
                putInt("fixtureFavoritesCount", videos.size)
                putLong("musicRefreshesAfterTenSourceChanges", unchangedMusic)
                putLong("personalRefreshesAfterTenSourceChanges", unchangedPersonal)
                putLong("musicRefreshesAfterMusicImport", changedMusic)
                putLong("personalRefreshesAfterPersonalChanges", changedPersonal)
            })
            assertEquals(0L, unchangedMusic)
            assertEquals(0L, unchangedPersonal)
            assertEquals(1L, changedMusic)
            assertEquals(1L, changedPersonal)
            assertEquals(songs.size + 1, model.state.value.music.size)
            assertEquals(newSong, model.state.value.music.first())
            assertEquals(newVideo, model.state.value.favorites.first())
            assertEquals(newVideo, model.state.value.history.first().media)
            assertEquals("新搜索词", model.state.value.searches.first())
        } finally {
            withContext(Dispatchers.Main) { owner.clear() }
            library.close()
            app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name)
            app.deleteSharedPreferences("$name-vod")
        }
    }

    @Test fun sourceRefreshKeepsRepositoryBatchAndUndoConsistent() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as FreedeskApplication
        val name = "owned-source-reloads-" + java.util.UUID.randomUUID()
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val owner = ViewModelStore()
        val sources = List(120) { index ->
            Source("source-$index", "Owned source $index", "https://example.invalid/api/$index", 1,
                origin = if (index < 60) "owned-a" else "owned-b")
        }
        val first = sources.first()
        val second = sources[1]
        try {
            library.saveSources(sources)
            library.startSourceBatch(sources.size)
            sources.forEach { library.recordSourceBatch(SourceCheckResult(it, SourceCheckState.UNSUPPORTED)) }
            library.finishSourceBatch(false)
            assertEquals(1, library.setSourcesEnabled(listOf(first), false).size)
            lateinit var model: AppModel
            withContext(Dispatchers.Main) { model = AppModel(app, library, prefs, vod); owner.put("owned", model) }
            suspend fun drain() = withTimeout(10_000) {
                do {
                    val pending = model.viewModelScope.coroutineContext[Job]!!.children.toList()
                    pending.joinAll()
                } while (model.viewModelScope.coroutineContext[Job]!!.children.any())
            }
            fun verify(undo: Int, validChecks: Int) = with(model.state.value) {
                assertEquals(120, this.sources.size)
                assertEquals(mapOf("owned-a" to 60, "owned-b" to 60), repositories.associate { it.origin to it.sources })
                assertEquals("owned-a", activeRepository)
                assertEquals(setOf("owned-a"), enabledRepositoryOrigins)
                assertEquals(undo, batchUndoCount)
                assertEquals(120, sourceBatch?.completed)
                assertEquals(validChecks, sourceBatch?.results?.size)
            }
            val sourceGeneration = AppModel::class.java.getDeclaredField("libraryGeneration").apply { isAccessible = true }
            drain()
            assertEquals(120, model.state.value.sources.size)
            assertNull(model.state.value.sourceBatch)
            assertEquals(0, model.state.value.batchUndoCount)
            val startupFetches = withContext(Dispatchers.Main) { sourceGeneration.getLong(model) }
            withContext(Dispatchers.Main) { model.page("来源") }
            drain()
            verify(1, 119)
            assertEquals(startupFetches, withContext(Dispatchers.Main) { sourceGeneration.getLong(model) })
            for (configured in listOf(false, true)) {
                val before = withContext(Dispatchers.Main) { sourceGeneration.getLong(model) }
                if (configured) assertTrue(prefs.edit().putString("origin", "owned-a").commit())
                android.os.Trace.beginSection("owned-source-reloads-$configured")
                try {
                    repeat(10) {
                        withContext(Dispatchers.Main) { model.page("设置"); model.page("来源") }
                        drain()
                        verify(1, 119)
                    }
                } finally { android.os.Trace.endSection() }
                val reads = withContext(Dispatchers.Main) { sourceGeneration.getLong(model) } - before
                assertEquals("Source reloads with an unchanged scope or a single explicit scope update", if (configured) 1L else 0L, reads)
            }
            library.saveSources(listOf(second.copy(url = "https://example.invalid/replacement")))
            val beforeChanged = withContext(Dispatchers.Main) { sourceGeneration.getLong(model) }
            withContext(Dispatchers.Main) { model.page("设置"); model.page("来源") }
            drain()
            verify(1, 118)
            assertEquals(beforeChanged + 1, withContext(Dispatchers.Main) { sourceGeneration.getLong(model) })
            assertFalse(model.state.value.sourceBatch!!.results.containsKey(second.id))
            withContext(Dispatchers.Main) { model.undoBatchDisable() }
            drain()
            verify(0, 119)
            assertTrue(model.state.value.sources.first { it.id == first.id }.enabled)
            val db = library.writableDatabase
            val savedSummary = db.rawQuery("SELECT payload FROM source_batch_summary WHERE id=1", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getString(0)
            }
            fun changeSummary(payload: String) {
                db.execSQL("UPDATE source_batch_summary SET payload=? WHERE id=1", arrayOf(payload))
                library.invalidateSourceData()
            }
            changeSummary("{")
            withContext(Dispatchers.Main) { model.page("设置"); model.page("来源") }
            drain()
            assertEquals(SourceBatchHistoryPhase.FAILED, model.state.value.sourceBatchHistoryPhase)
            assertEquals(120, model.state.value.sources.size)
            changeSummary(savedSummary)
            withContext(Dispatchers.Main) { model.retrySourceBatchHistory() }
            drain()
            assertEquals(SourceBatchHistoryPhase.READY, model.state.value.sourceBatchHistoryPhase)
            verify(0, 119)
            instrumentation.sendStatus(0, android.os.Bundle().apply { putInt("ownedSourceReloadPid", android.os.Process.myPid()) })
        } finally {
            withContext(Dispatchers.Main) { owner.clear() }
            library.close()
            app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name)
            app.deleteSharedPreferences("$name-vod")
        }
    }

    @Test fun measureSavedBatchAtHomeAndSourceEntry() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as FreedeskApplication
        assertEquals("com.freedesk.tv.performance748", app.packageName)
        val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        require(version in setOf("1.0.176", "1.0.177"))
        val name = "owned-batch-entry-" + java.util.UUID.randomUUID()
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val sources = List(1200) { index ->
            Source("owned-$index", "Source $index", "https://example.invalid/api/$index", 1,
                origin = "owned-cold", siteConfig = """{"remark":"${"sample".repeat(120)}"}""")
        }
        val samples = org.json.JSONArray()
        try {
            assertTrue(prefs.edit().putString("origin", "owned-cold")
                .putStringSet("enabled_origins", setOf("owned-cold")).commit())
            library.saveSources(sources)
            library.startSourceBatch(sources.size)
            sources.forEach { library.recordSourceBatch(SourceCheckResult(it, SourceCheckState.UNSUPPORTED)) }
            library.finishSourceBatch(false)
            repeat(8) { index ->
                val owner = ViewModelStore()
                try {
                    val (model, started) = withContext(Dispatchers.Main) {
                        val begin = android.os.SystemClock.elapsedRealtimeNanos()
                        val model = AppModel(app, library, prefs, vod)
                        owner.put("owned", model)
                        model to begin
                    }
                    val ready = withTimeout(15_000) { model.state.first { it.sources.size == sources.size } }
                    val sourcesNs = android.os.SystemClock.elapsedRealtimeNanos() - started
                    assertEquals("首页", ready.page)
                    val batchBeforeEntry = ready.sourceBatch?.results?.size ?: 0
                    assertEquals(if (version == "1.0.176") sources.size else 0, batchBeforeEntry)
                    val entryTime = withContext(Dispatchers.Main) {
                        val begin = android.os.SystemClock.elapsedRealtimeNanos()
                        model.page("来源")
                        begin
                    }
                    val loaded = withTimeout(15_000) {
                        model.state.first { it.page == "来源" && it.sourceBatch?.results?.size == sources.size }
                    }
                    val batchNs = android.os.SystemClock.elapsedRealtimeNanos() - entryTime
                    assertEquals(sources.size, loaded.sourceBatch?.completed)
                    assertEquals(sources.mapTo(hashSetOf()) { it.id }, loaded.sourceBatch?.results?.keys)
                    samples.put(org.json.JSONObject().put("warmup", index < 2).put("sourcesNs", sourcesNs)
                        .put("sourcePageBatchNs", batchNs).put("batchBeforeEntry", batchBeforeEntry))
                } finally { withContext(Dispatchers.Main) { owner.clear() } }
            }
            inst.sendStatus(0, android.os.Bundle().apply {
                putString("ownedSourceBatchEntry", org.json.JSONObject().put("version", version)
                    .put("sourceCount", sources.size).put("samples", samples).toString())
            })
        } finally {
            library.close()
            app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name)
            app.deleteSharedPreferences("$name-vod")
        }
    }

    private fun repositoryMatrix(renderUi: Boolean, verifyStorage: Boolean = false) = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as FreedeskApplication
        var activity: MainActivity? = null
        val frameThread = if (renderUi) android.os.HandlerThread("owned-navigation-frames").apply { start() } else null
        val framePhase = java.util.concurrent.atomic.AtomicInteger(-1)
        val frames = java.util.Collections.synchronizedList(mutableListOf<LongArray>())
        val actions = org.json.JSONArray()
        val frameListener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
            val phase = framePhase.get()
            if (phase >= 0 && metrics.getMetric(android.view.FrameMetrics.FIRST_DRAW_FRAME) == 0L) {
                frames.add(longArrayOf(phase.toLong(), metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.DEADLINE), dropped.toLong(),
                    metrics.getMetric(android.view.FrameMetrics.LAYOUT_MEASURE_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.DRAW_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.SYNC_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.COMMAND_ISSUE_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.UNKNOWN_DELAY_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.INPUT_HANDLING_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.ANIMATION_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.SWAP_BUFFERS_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.GPU_DURATION),
                    metrics.getMetric(android.view.FrameMetrics.INTENDED_VSYNC_TIMESTAMP)))
            }
        }
        val name = "repository-return-" + java.util.UUID.randomUUID()
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val owner = ViewModelStore()
        val requests = java.util.concurrent.atomic.AtomicInteger()
        val forceStatic = renderUi && InstrumentationRegistry.getArguments().getString("forceStaticMotion") == "true"
        val displayPreferences = app.getSharedPreferences("display", 0)
        val displayBackup = listOf("reduceMotion", "lowPower").associateWith {
            if (displayPreferences.contains(it)) displayPreferences.getBoolean(it, false) else null
        }
        val proof = org.json.JSONObject().put("status", "running").put("scope", if (renderUi) "Rendered FreedeskApp; semantic sidebar clicks" else "AppModel; not rendered UI")
            .put("forcedStaticMotion", forceStatic)
        suspend fun until(check: () -> Boolean) = withTimeout(10_000) { while (!check()) delay(20) }
        fun find(label: String): android.view.accessibility.AccessibilityNodeInfo? {
            inst.uiAutomation.clearCache()
            fun visit(node: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.text?.toString() == label) return node
                repeat(node.childCount) { visit(node.getChild(it))?.let { match -> return match } }
                return null
            }
            return visit(inst.uiAutomation.rootInActiveWindow)
        }
        suspend fun click(label: String) {
            until { find(label) != null }
            var node = requireNotNull(find(label))
            while (!node.isClickable && node.parent != null) node = node.parent
            actions.put(org.json.JSONObject().put("atNs", System.nanoTime()).put("target", label).put("repositoryIndex", framePhase.get()))
            assertTrue("Cannot click $label", node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            if (forceStatic) check(displayPreferences.edit().putBoolean("reduceMotion", true).putBoolean("lowPower", false).commit())
            OwnedMediaHttpServer { request ->
                requests.incrementAndGet()
                val prefix = if (request.path.startsWith("/changed")) "changed" else if (request.path.startsWith("/b")) "b" else "a"
                val rows = org.json.JSONArray()
                repeat(100) { rows.put(org.json.JSONObject().put("vod_id", "$prefix-$it").put("vod_name", "$prefix item $it")) }
                OwnedMediaHttpServer.Reply(org.json.JSONObject().put("list", rows).put("page", 1).put("pagecount", 1).toString().toByteArray())
            }.use { server ->
                val a = Source("$name-a", "Owned A", server.url + "/a", 1, origin = "$name-a")
                val b = Source("$name-b", "Owned B", server.url + "/b", 1, origin = "$name-b")
                library.saveSources(listOf(a, b))
                prefs.edit().putString("origin", a.origin).putStringSet("enabled_origins", setOf(a.origin, b.origin)).commit()
                lateinit var model: AppModel
                withContext(Dispatchers.Main) { model = AppModel(app, library, prefs, vod); owner.put("owned", model) }
                until { model.state.value.sources.size == 2 }
                if (renderUi) {
                    activity = inst.startActivitySync(android.content.Intent(app, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                    withContext(Dispatchers.Main) { activity!!.window.addOnFrameMetricsAvailableListener(frameListener, android.os.Handler(frameThread!!.looper)) }
                    withContext(Dispatchers.Main) { activity!!.setContent {
                        val state by model.state.collectAsState()
                        FreedeskApp(state, model, null, {}, {}, {}, {}, 0)
                    } }
                }
                for (source in listOf(a, b)) {
                    withContext(Dispatchers.Main) { model.page("影视"); model.browse(source) }
                    until { !model.state.value.busy && model.state.value.items.size == 100 }
                    val items = model.state.value.items
                    if (renderUi) until { find(items.first().title) != null }
                    val count = requests.get()
                    framePhase.set(if (source == a) 0 else 1)
                    if (renderUi) android.os.Trace.beginSection("owned-catalog-returns-" + if (source == a) "a" else "b")
                    try {
                    repeat(10) {
                        if (renderUi) {
                            click("设置")
                            until { model.state.value.page == "设置" && find("外观") != null }
                            click("影视")
                            until { model.state.value.page == "影视" && find(items.first().title) != null }
                        } else withContext(Dispatchers.Main) {
                            model.catalogFocused(items[73].id, 73)
                            model.page("设置"); model.page("影视"); model.restoreVodPage()
                        }
                        until { model.state.value.items.size == 100 }
                        assertEquals(items, model.state.value.items)
                        if (!renderUi) assertEquals(73, model.state.value.catalogAnchorIndex)
                        assertEquals(source.id, model.state.value.selectedSource)
                        assertEquals(count, requests.get())
                    }
                    } finally { framePhase.set(-1); if (renderUi) android.os.Trace.endSection() }
                }
                if (verifyStorage) {
                    val cacheDirectory = java.io.File(app.cacheDir, "music-assets-v1")
                    cacheDirectory.mkdirs()
                    val ownedFile = java.io.File(cacheDirectory, "$name.bin")
                    fun cacheBytes() = cacheDirectory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    try {
                        ownedFile.writeBytes(ByteArray(4096))
                        val firstSize = cacheBytes() / 1024
                        click("设置")
                        click("存储")
                        until { find("音乐资源缓存 · $firstSize KiB") != null }
                        click("外观")
                        until { find("主题") != null }
                        ownedFile.appendBytes(ByteArray(8192))
                        val secondSize = cacheBytes() / 1024
                        assertEquals(firstSize + 8, secondSize)
                        click("存储")
                        until { find("音乐资源缓存 · $secondSize KiB") != null }
                        proof.put("storageFirstKiB", firstSize).put("storageSecondKiB", secondSize)
                            .put("storageRefreshAfterReentry", true)
                    } finally { ownedFile.delete() }
                }
                withContext(Dispatchers.Main) { model.toggleRepository(b.origin) }
                assertTrue(model.state.value.items.isEmpty())
                assertFalse(b.origin in model.state.value.enabledRepositoryOrigins)
                assertTrue(a.origin in model.state.value.enabledRepositoryOrigins)
                withContext(Dispatchers.Main) { model.toggleRepository(b.origin); model.browse(b) }
                until { !model.state.value.busy && model.state.value.items.size == 100 }
                val changed = b.copy(url = server.url + "/changed")
                library.saveSources(listOf(a, changed))
                withContext(Dispatchers.Main) { model.page("来源") }
                until { model.state.value.sources.any { it.id == b.id && it.url == changed.url } }
                val before = requests.get()
                withContext(Dispatchers.Main) { model.page("影视"); model.restoreVodPage() }
                until { !model.state.value.busy && model.state.value.items.size == 100 }
                assertTrue(model.state.value.items.all { it.remoteId.startsWith("changed-") })
                assertTrue(requests.get() > before)
                proof.put("status", "passed").put("repositories", 2).put("returnsPerRepository", 10)
                    .put("itemsPerReturn", 100).put("returnNetworkRequests", 0)
                    .put("disabledRepositoryCleared", true).put("changedConfigurationRefetched", true)
            }
        } finally {
            withContext(Dispatchers.Main) {
                activity?.window?.removeOnFrameMetricsAvailableListener(frameListener)
                activity?.setContent {}; activity?.finish(); owner.clear()
            }
            frameThread?.quitSafely(); frameThread?.join(2000)
            library.close(); app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name); app.deleteSharedPreferences("$name-vod")
            if (forceStatic) {
                val restore = displayPreferences.edit()
                displayBackup.forEach { (key, value) -> if (value == null) restore.remove(key) else restore.putBoolean(key, value) }
                check(restore.commit())
            }
            if (renderUi) {
                proof.put("frameMetrics", org.json.JSONArray(synchronized(frames) { frames.map { org.json.JSONArray(it.toList()) } }))
                    .put("navigationActions", actions)
                    .put("frameColumns", org.json.JSONArray(listOf("repositoryIndex", "totalNs", "deadlineNs", "droppedReports",
                        "layoutNs", "drawNs", "syncNs", "commandNs", "unknownDelayNs", "inputNs", "animationNs", "swapNs", "gpuNs", "intendedVsyncNs")))
            }
            val proofLabel = InstrumentationRegistry.getArguments().getString("ownedProofLabel").orEmpty()
            require(proofLabel.isEmpty() || proofLabel.matches(Regex("[a-z0-9-]{1,48}")))
            val proofName = if (verifyStorage) "storage-reentry-752.json" else if (renderUi && proofLabel.isNotEmpty()) "repository-return-ui-$proofLabel.json"
                else if (renderUi) "repository-return-ui-752.json" else "repository-return-matrix-752.json"
            java.io.File(app.filesDir, proofName).writeText(proof.toString(2))
        }
    }

    @Test fun returnRestoresCompleteCatalogWithoutNetworkAndRejectsDisabledSource() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FreedeskApplication
        val name = "browse-test-" + java.util.UUID.randomUUID()
        val library = LibraryStore(app, "$name.db")
        val prefs = app.getSharedPreferences(name, 0)
        val vod = app.getSharedPreferences("$name-vod", 0)
        val owner = ViewModelStore()
        val requests = java.util.concurrent.atomic.AtomicInteger()
        suspend fun until(check: () -> Boolean) = withTimeout(5000) { while (!check()) delay(20) }
        try {
            OwnedMediaHttpServer {
                requests.incrementAndGet()
                OwnedMediaHttpServer.Reply("""{"class":[{"type_id":"movie","type_name":"Movies"}],"list":[{"vod_id":"1","vod_name":"One"},{"vod_id":"2","vod_name":"Two"}],"page":1,"pagecount":1}""".toByteArray())
            }.use { server ->
                val source = Source(name, "Owned", server.url + "/cms", 1, origin = name)
                library.saveSources(listOf(source))
                prefs.edit().putString("origin", name).putStringSet("enabled_origins", setOf(name)).commit()
                lateinit var model: AppModel
                withContext(Dispatchers.Main) { model = AppModel(app, library, prefs, vod); owner.put("owned", model) }
                until { model.state.value.sources.isNotEmpty() }
                withContext(Dispatchers.Main) { model.page("影视"); model.browse(source) }
                until { !model.state.value.busy && model.state.value.items.size == 2 }
                val before = model.state.value
                val count = requests.get()
                withContext(Dispatchers.Main) {
                    model.catalogFocused(before.items.last().id, 1)
                    model.page("设置"); model.page("影视")
                    model.page("设置")
                }
                withTimeout(5000) { model.viewModelScope.coroutineContext[Job]!!.children.toList().joinAll() }
                assertEquals("设置", model.state.value.page)
                assertTrue(model.state.value.items.isEmpty())
                withContext(Dispatchers.Main) { model.page("影视") }
                until { model.state.value.items.size == 2 }
                assertEquals(count, requests.get())
                assertEquals(before.items, model.state.value.items)
                assertEquals(before.catalogNextPage, model.state.value.catalogNextPage)
                assertEquals(before.items.last().id, model.state.value.catalogAnchor)
                assertEquals(1, model.state.value.catalogAnchorIndex)
                library.saveSources(listOf(source.copy(enabled = false)))
                withContext(Dispatchers.Main) { model.page("设置"); model.page("影视") }
                until { model.state.value.sources.singleOrNull()?.enabled == false }
                assertTrue(model.state.value.items.isEmpty())
                assertTrue(model.state.value.selectedSource.isBlank())
                assertEquals(count, requests.get())
            }
        } finally {
            withContext(Dispatchers.Main) { owner.clear() }
            library.close(); app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name); app.deleteSharedPreferences("$name-vod")
        }
    }

    @Test fun rapidNavigationKeepsInitialSourcesAndPersonalMutationsDoNotReloadLibrary() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as FreedeskApplication
        val name = "navigation-test-" + java.util.UUID.randomUUID()
        val prefs = app.getSharedPreferences(name, 0)
        val library = LibraryStore(app, "$name.db")
        val owner = ViewModelStore()
        val sourceUrl = "https://example.invalid/api"
        val origin = "https://example.invalid/$name.json"
        val source = Source(stableId(origin, sourceUrl), "Owned source", sourceUrl, 1, origin = origin)
        val media = Media(name, source.id, "one", "Owned video")
        val initialSong = media.copy(id = "$name-song", domain = "music", title = "Owned music")
        suspend fun until(check: () -> Boolean) = withTimeout(5000) { while (!check()) delay(20) }
        try {
            library.saveSources(listOf(source))
            library.saveHistory(media, "Owned episode", 12_000, 120_000)
            library.saveMusic(listOf(initialSong))
            prefs.edit().putString("origin", origin).putStringSet("enabled_origins", setOf(origin)).commit()
            lateinit var model: AppModel
            withContext(Dispatchers.Main) {
                model = AppModel(app, library, prefs)
                owner.put("owned", model)
                // Take the music route before the first Home results can be published.
                model.page("我的")
                model.page("音乐")
                model.page("首页")
            }
            until {
                val state = model.state.value
                state.sources.any { it.id == source.id } && state.history.any { it.media.id == media.id } &&
                    state.music == listOf(initialSong)
            }
            val field = AppModel::class.java.getDeclaredField("libraryGeneration").apply { isAccessible = true }
            val personalField = AppModel::class.java.getDeclaredField("personalGeneration").apply { isAccessible = true }
            val musicField = AppModel::class.java.getDeclaredField("musicGeneration").apply { isAccessible = true }
            val fullLoads = withContext(Dispatchers.Main) { field.getLong(model) }
            val personalLoads = withContext(Dispatchers.Main) { personalField.getLong(model) }
            assertEquals("Early music entry should share the initial read", 1L,
                withContext(Dispatchers.Main) { musicField.getLong(model) })
            withContext(Dispatchers.Main) {
                repeat(10) { model.page("影视"); model.page("设置"); model.page("我的"); model.page("首页") }
            }
            until { model.state.value.page == "首页" && model.state.value.history.any { it.media.id == media.id } }
            assertEquals(fullLoads, withContext(Dispatchers.Main) { field.getLong(model) })
            assertEquals("Unchanged personal data must not be queried on return", personalLoads,
                withContext(Dispatchers.Main) { personalField.getLong(model) })
            assertEquals(source.id, model.state.value.sources.single().id)
            val song = initialSong.copy(title = "Updated owned music")
            library.saveMusic(listOf(song))
            withContext(Dispatchers.Main) { model.page("音乐") }
            until { model.state.value.music == listOf(song) }
            val musicLoads = withContext(Dispatchers.Main) { musicField.getLong(model) }
            repeat(10) {
                withContext(Dispatchers.Main) { model.page("首页"); model.page("音乐") }
                withTimeout(5000) { model.viewModelScope.coroutineContext[Job]!!.children.toList().joinAll() }
            }
            assertEquals("Unchanged local music must not be queried on return", musicLoads,
                withContext(Dispatchers.Main) { musicField.getLong(model) })
            assertEquals(listOf(song), model.state.value.music)
            assertEquals(fullLoads, withContext(Dispatchers.Main) { field.getLong(model) })
            withContext(Dispatchers.Main) { model.favorite(media) }
            until { model.state.value.favorites.any { it.id == media.id } }
            // The playback service writes history while the page model is already alive.
            library.saveHistory(media, "Owned episode", 40_000, 120_000)
            withContext(Dispatchers.Main) { model.page("我的") }
            until { model.state.value.history.firstOrNull()?.position == 40_000L }
            library.rememberSearch("Owned query")
            withContext(Dispatchers.Main) { model.page("搜索") }
            until { model.state.value.searches.firstOrNull() == "Owned query" }
            withContext(Dispatchers.Main) { model.deleteHistory(media) }
            until { model.state.value.history.isEmpty() }
            assertEquals(fullLoads, withContext(Dispatchers.Main) { field.getLong(model) })
            library.saveSources(listOf(source.copy(enabled = false)))
            withContext(Dispatchers.Main) { model.page("来源") }
            until { model.state.value.sources.singleOrNull()?.enabled == false }
            assertTrue(withContext(Dispatchers.Main) { field.getLong(model) } > fullLoads)
            val raw = """{"sites":[{"key":"owned-rekey","name":"Owned source","type":1,"api":"https://example.invalid/new-api"}]}"""
            val rebuilt = CatalogParser.import(raw, origin)
            library.commitImport(rebuilt, name, raw)
            withContext(Dispatchers.Main) { model.page("音乐") }
            until { model.state.value.music.singleOrNull()?.sourceId == rebuilt.sources.single().id }
            assertEquals(musicLoads + 1, withContext(Dispatchers.Main) { musicField.getLong(model) })
        } finally {
            withContext(Dispatchers.Main) { owner.clear() }
            library.close()
            app.deleteDatabase("$name.db")
            app.deleteSharedPreferences(name)
        }
    }
}
