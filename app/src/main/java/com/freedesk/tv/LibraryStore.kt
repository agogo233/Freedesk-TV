package com.freedesk.tv

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

class FreedeskApplication : android.app.Application(), coil.ImageLoaderFactory {
    private fun currentProcessSuffix(): String {
        val raw = if (android.os.Build.VERSION.SDK_INT >= 28) {
            runCatching { getProcessName() }.getOrNull().orEmpty()
        } else {
            runCatching {
                java.io.File("/proc/self/cmdline").readText(Charsets.UTF_8).substringBefore('\u0000').trim()
            }.getOrNull().orEmpty()
        }
        return raw.substringAfterLast(':', "")
    }

    override fun onCreate() {
        super.onCreate()
        val suffix = currentProcessSuffix()
        // Android 9+ forbids two processes opening the same WebView data directory.
        // Keep source login, the main login profile, and YouTube device verification isolated.
        if (android.os.Build.VERSION.SDK_INT >= 28 && (suffix == "sources" || suffix == "youtube")) {
            android.webkit.WebView.setDataDirectorySuffix(suffix)
        }
        // 极速冷启动：主线程仅记录存储路径（<0.1ms，零磁盘 IO、零线程创建），
        // 首帧稳定 450ms 后统一由单个低优先级后台线程串行预热，避免与首帧抢占 ARMv7 CPU。
        NetworkRulesStore.bindOnly(this)
        if (suffix.isEmpty()) {
            SkipMemoryStore.bindOnly(this)
            ParserHealthMemory.bindOnly(java.io.File(cacheDir, "parser-health-v1.json"))
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                runCatching { NetworkRulesStore.warmLoad() }
                if (suffix.isEmpty()) {
                    runCatching { SkipMemoryStore.warmLoad() }
                    runCatching { ParserHealthMemory.warmLoad() }
                }
            }, "freedesk-bg-warmup").apply { isDaemon = true }.start()
        }, 450L)
    }
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun newImageLoader(): coil.ImageLoader = coil.ImageLoader.Builder(this)
        .okHttpClient { HostHttp.images }
        .bitmapConfig(android.graphics.Bitmap.Config.RGB_565)
        .allowHardware(true)
        .precision(coil.size.Precision.INEXACT)
        .decoderDispatcher(kotlinx.coroutines.Dispatchers.IO.limitedParallelism(3))
        .respectCacheHeaders(false)
        .eventListener(object : coil.EventListener {
            override fun onError(request: coil.request.ImageRequest, result: coil.request.ErrorResult) {
                val host = runCatching { java.net.URI(request.data.toString()).host }.getOrNull().orEmpty()
                android.util.Log.w("FreedeskPoster", "load fail host=$host err=${result.throwable.javaClass.simpleName}:${result.throwable.message?.take(80)}")
            }
        })
        .memoryCache {
            coil.memory.MemoryCache.Builder(this).maxSizePercent(0.18).build()
        }
        .diskCache {
            coil.disk.DiskCache.Builder()
                .directory(java.io.File(cacheDir, "image_cache"))
                .maxSizeBytes(128L * 1024 * 1024)
                .build()
        }
        .build()
    val sourceRuntime by lazy { SourceRuntimeClient(this) }
    val library by lazy { LibraryStore(this) }
    val reminders by lazy { ReminderStore(this) }
    val epgCache by lazy { EpgCache(java.io.File(filesDir, "epg-cache")) }
    internal val musicIndexer by lazy { MusicIndexer(this) }
}

internal data class PersonalDataVersion(val favorites: Long = 0L, val history: Long = 0L, val searches: Long = 0L)

class LibraryStore(context: Context, name: String = "freedesk.db") : SQLiteOpenHelper(context, name, null, 15), java.io.Closeable {
    // PlaybackService and AppModel share this store in the main process.
    private val personalChanges = MutableStateFlow(PersonalDataVersion())
    private val musicChanges = java.util.concurrent.atomic.AtomicLong()
    private val sourceChanges = java.util.concurrent.atomic.AtomicLong()
    internal val personalDataChanges = personalChanges.asStateFlow()
    internal val musicDataVersion: Long get() = musicChanges.get()
    internal val sourceDataVersion: Long get() = sourceChanges.get()
    internal fun invalidatePersonalData() {
        personalChanges.update { PersonalDataVersion(it.favorites + 1, it.history + 1, it.searches + 1) }
    }
    internal fun invalidateSourceData() { sourceChanges.incrementAndGet() }
    private fun invalidateRekeyedMedia() {
        personalChanges.update { it.copy(favorites = it.favorites + 1, history = it.history + 1) }
        musicChanges.incrementAndGet()
    }
    data class ImportCommit(val revision: Int, val removed: Int, val invalidateRuntime: Boolean)
    data class RepositoryDeletion(val origin: String, val sources: Int, val snapshots: Int, val token: String)
    data class ConfigRevision(val origin: String, val revision: Int, val digest: String, val raw: String, val base: String)
    data class RevisionSummary(val revision: Int, val created: Long, val issue: String)
    data class RevisionHistory(val origin: String, val active: Int, val entries: List<RevisionSummary>)
    data class RevisionRestore(val expected: RepositoryDeletion, val snapshot: ConfigRevision, val preview: ImportResult)
    data class RepositoryChoice(val origin: String, val sources: Int, val revision: Int, val warehouses: Int = 0)
    private val warehouseCounts = android.util.LruCache<String, Int>(64)
    init { setWriteAheadLoggingEnabled(true) }
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        setWriteAheadLoggingEnabled(true)
        runCatching { db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() } }
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sources(id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE favorites(id TEXT PRIMARY KEY, payload TEXT NOT NULL, updated INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE history(id TEXT PRIMARY KEY, payload TEXT NOT NULL, episode TEXT NOT NULL, position INTEGER NOT NULL, duration INTEGER NOT NULL, updated INTEGER NOT NULL, line TEXT NOT NULL DEFAULT '')")
        db.execSQL("CREATE TABLE music(id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
        db.execSQL("CREATE TABLE search(term TEXT PRIMARY KEY, updated INTEGER NOT NULL)")
        createMusicSession(db)
        createPlaylists(db)
        createMusicLocations(db)
        createMusicIndex(db)
        createRepositories(db)
        createMigrationUndo(db)
        createSourceBatchTables(db)
        createPersonalRecencyIndexes(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE history ADD COLUMN line TEXT NOT NULL DEFAULT ''")
        if (oldVersion < 3) createMusicSession(db)
        if (oldVersion >= 3 && oldVersion < 4) db.execSQL("ALTER TABLE music_session ADD COLUMN navigation TEXT NOT NULL DEFAULT '{}'")
        if (oldVersion < 5) createPlaylists(db)
        if (oldVersion < 6) createMusicLocations(db)
        if (oldVersion < 7) createMusicIndex(db)
        else if (oldVersion < 8) addMusicMetadata(db)
        if (oldVersion < 9) createRepositories(db)
        if (oldVersion < 10) createMigrationUndo(db)
        if (oldVersion < 11) recoverPlaybackFlags(db)
        if (oldVersion < 12) {
            if (oldVersion >= 9) db.execSQL("ALTER TABLE config_snapshots ADD COLUMN base TEXT NOT NULL DEFAULT ''")
            recoverActiveSnapshotBases(db)
        }
        if (oldVersion < 13) {
            if (oldVersion >= 7) db.execSQL("ALTER TABLE music_tracks ADD COLUMN added_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX IF NOT EXISTS music_tracks_added ON music_tracks(added_at,id)")
        }
        if (oldVersion < 14) createSourceBatchTables(db)
        if (oldVersion < 15) createPersonalRecencyIndexes(db)
    }
    private fun createPersonalRecencyIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS favorites_updated_desc ON favorites(updated DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS history_updated_desc ON history(updated DESC)")
    }
    private fun recoverActiveSnapshotBases(db: SQLiteDatabase) {
        val stored = db.rawQuery("SELECT payload FROM sources", null).use { c -> buildList {
            while (c.moveToNext()) runCatching { Source.from(JSONObject(c.getString(0))) }.getOrNull()?.let { add(it) }
        } }.groupBy { it.origin }
        db.rawQuery("SELECT r.origin,s.repository_id,s.revision,s.raw,s.digest FROM repositories r JOIN config_snapshots s ON s.repository_id=r.repository_id AND s.revision=r.active_revision WHERE s.base=''", null).use { cursor ->
            while (cursor.moveToNext()) {
                val origin = cursor.getString(0); val raw = cursor.getString(3)
                if (stableId(raw) != cursor.getString(4)) continue
                val current = stored[origin].orEmpty()
                val verified = current.map { it.configBase }.filter(String::isNotBlank).distinct().filter { base ->
                    runCatching {
                        requireSnapshotBase(base)
                        val declared = CatalogParser.import(raw, origin, base).sources
                        declared.isNotEmpty() && declared.all { candidate -> current.any { old ->
                            old.configBase == base && old.kind == candidate.kind &&
                                (old.id == candidate.id || old.siteKey.isBlank() && old.id == stableId(origin, old.url) && old.name == candidate.name) &&
                                candidate.copy(id = old.id, siteKey = old.siteKey).configDigest == old.configDigest
                        } }
                    }.getOrDefault(false)
                }.singleOrNull() ?: continue
                // Only the active revision is witnessed by current source payloads; never infer older redirect paths.
                db.update("config_snapshots", ContentValues().apply { put("base", verified) }, "repository_id=? AND revision=?", arrayOf(cursor.getString(1), cursor.getInt(2).toString()))
            }
        }
    }
    private fun requireSnapshotBase(base: String) {
        require(base.isNotBlank() && base.toByteArray().size <= 8192) { "配置基准地址缺失或过长" }
        val uri = java.net.URI(base)
        require(uri.isAbsolute && uri.scheme in setOf("http", "https", "content", "file", "pairing")) { "配置基准地址无效" }
        if (uri.scheme in setOf("http", "https")) CatalogParser.httpUrl(base)
    }
    private fun recoverPlaybackFlags(db: SQLiteDatabase) {
        val snapshots = mutableMapOf<Pair<String, String>, List<Source>>()
        db.rawQuery("SELECT id,payload FROM sources", null).use { cursor ->
            while (cursor.moveToNext()) {
                val payload = runCatching { JSONObject(cursor.getString(1)) }.getOrNull() ?: continue
                if (payload.has("vipFlags")) continue
                val source = runCatching { Source.from(payload) }.getOrNull() ?: continue
                if (source.origin.isBlank()) continue
                val base = source.configBase.ifBlank { source.origin }
                val candidates = snapshots.getOrPut(source.origin to base) {
                    val raw = db.rawQuery("SELECT s.raw,s.digest FROM repositories r JOIN config_snapshots s ON s.repository_id=r.repository_id AND s.revision=r.active_revision WHERE r.repository_id=?",
                        arrayOf(stableId(source.origin))).use { if (it.moveToFirst()) it.getString(0).takeIf { text -> stableId(text) == it.getString(1) } else null }
                    if (raw == null) emptyList() else runCatching { CatalogParser.import(raw, source.origin, base).sources }.getOrDefault(emptyList())
                }
                // Match all legacy execution-context fields; tolerate old IDs and missing siteKey/base only.
                val matched = candidates.singleOrNull { candidate -> candidate.kind == source.kind &&
                    candidate.copy(id = source.id, siteKey = source.siteKey, configBase = source.configBase, vipFlags = emptyList()).configDigest == source.configDigest } ?: continue
                payload.put("vipFlags", JSONArray(matched.vipFlags))
                if (source.kind == 3 && source.copy(vipFlags = matched.vipFlags).configDigest != source.configDigest) {
                    payload.put("runtimeSha256", "").put("runtimeConfigDigest", "").put("runtimeApprovedAt", 0).put("webParseApproved", false)
                        .put("health", "L0 · 已恢复仓库解析标识，请重新核查执行").put("checkedAt", 0)
                }
                db.update("sources", ContentValues().apply { put("payload", payload.toString()) }, "id=?", arrayOf(cursor.getString(0)))
            }
        }
    }
    private fun createMigrationUndo(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE migration_undo(id INTEGER PRIMARY KEY CHECK(id=1), payload TEXT NOT NULL)")
    }
    private fun createMusicIndex(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE music_tracks(id TEXT PRIMARY KEY, location_id TEXT NOT NULL, location_name TEXT NOT NULL DEFAULT '', path TEXT NOT NULL, title TEXT NOT NULL, payload TEXT NOT NULL, available INTEGER NOT NULL, generation TEXT NOT NULL, artist TEXT NOT NULL DEFAULT '', album TEXT NOT NULL DEFAULT '', album_artist TEXT NOT NULL DEFAULT '', duration INTEGER NOT NULL DEFAULT 0, disc INTEGER NOT NULL DEFAULT 0, track INTEGER NOT NULL DEFAULT 0, year INTEGER NOT NULL DEFAULT 0, format TEXT NOT NULL DEFAULT '', added_at INTEGER NOT NULL DEFAULT 0, UNIQUE(location_id,path))")
        db.execSQL("CREATE INDEX music_tracks_location_title ON music_tracks(location_id,title,id)")
        db.execSQL("CREATE INDEX music_tracks_location_album ON music_tracks(location_id,album,disc,track,title,id)")
        db.execSQL("CREATE INDEX music_tracks_location_artist ON music_tracks(location_id,artist,title,id)")
        db.execSQL("CREATE INDEX music_tracks_added ON music_tracks(added_at,id)")
        db.execSQL("CREATE TABLE music_scans(id TEXT PRIMARY KEY, location_id TEXT NOT NULL, scope TEXT NOT NULL, revision INTEGER NOT NULL, status TEXT NOT NULL, visited INTEGER NOT NULL DEFAULT 0, processed INTEGER NOT NULL DEFAULT 0, failed INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE music_scan_items(run_id TEXT NOT NULL, path TEXT NOT NULL, title TEXT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(run_id,path))")
    }
    private fun addMusicMetadata(db: SQLiteDatabase) {
        listOf("artist TEXT NOT NULL DEFAULT ''", "album TEXT NOT NULL DEFAULT ''", "album_artist TEXT NOT NULL DEFAULT ''",
            "duration INTEGER NOT NULL DEFAULT 0", "disc INTEGER NOT NULL DEFAULT 0", "track INTEGER NOT NULL DEFAULT 0",
            "year INTEGER NOT NULL DEFAULT 0", "format TEXT NOT NULL DEFAULT ''").forEach { db.execSQL("ALTER TABLE music_tracks ADD COLUMN $it") }
        db.execSQL("CREATE INDEX music_tracks_location_album ON music_tracks(location_id,album,disc,track,title,id)")
        db.execSQL("CREATE INDEX music_tracks_location_artist ON music_tracks(location_id,artist,title,id)")
    }
    private fun createMusicLocations(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE music_locations(id TEXT PRIMARY KEY, kind TEXT NOT NULL, name TEXT NOT NULL, root TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, revision INTEGER NOT NULL DEFAULT 0)")
        db.execSQL("INSERT INTO music_locations(id,kind,name) VALUES('nas','smb','默认 NAS'),('webdav','webdav','默认 WebDAV')")
    }
    private fun createPlaylists(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE playlists(id TEXT PRIMARY KEY, name TEXT NOT NULL UNIQUE COLLATE NOCASE, tracks TEXT NOT NULL, revision INTEGER NOT NULL)")
    }
    private fun createRepositories(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE repositories(repository_id TEXT PRIMARY KEY, origin TEXT NOT NULL, name TEXT NOT NULL, active_revision INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE config_snapshots(repository_id TEXT NOT NULL, revision INTEGER NOT NULL, digest TEXT NOT NULL, raw TEXT NOT NULL, created INTEGER NOT NULL, base TEXT NOT NULL DEFAULT '', PRIMARY KEY(repository_id, revision))")
    }
    fun activeRevision(origin: String): Int = readableDatabase.rawQuery("SELECT active_revision FROM repositories WHERE origin=?", arrayOf(origin)).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    fun revisions(): Map<String, Int> = readableDatabase.rawQuery("SELECT origin,active_revision FROM repositories", null).use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), c.getInt(1)) }
    }
    fun saveSnapshot(origin: String, name: String, raw: String, base: String = origin): Int {
        requireSnapshotBase(base)
        val repositoryId = stableId(origin)
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        val savedRevision = try {
            val current = db.rawQuery("SELECT active_revision FROM repositories WHERE repository_id=?", arrayOf(repositoryId)).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            val revision = current + 1
            db.insertWithOnConflict("repositories", null, ContentValues().apply {
                put("repository_id", repositoryId); put("origin", origin); put("name", name); put("active_revision", revision); put("updated", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.insertWithOnConflict("config_snapshots", null, ContentValues().apply {
                put("repository_id", repositoryId); put("revision", revision); put("digest", stableId(raw)); put("raw", raw); put("base", base); put("created", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL("DELETE FROM config_snapshots WHERE repository_id=? AND revision <= ? - 5", arrayOf(repositoryId, revision.toString()))
            db.setTransactionSuccessful()
            revision
        } finally { db.endTransaction() }
        if (!db.inTransaction()) invalidateSourceData()
        return savedRevision
    }
    fun readSnapshot(origin: String, revision: Int): ConfigRevision? = readableDatabase.rawQuery(
        "SELECT digest,raw,base FROM config_snapshots WHERE repository_id=? AND revision=?", arrayOf(stableId(origin), revision.toString())).use { c ->
        if (!c.moveToFirst()) null else {
            val raw = c.getString(1); val base = c.getString(2)
            require(raw.toByteArray().size <= 4 * 1024 * 1024 && stableId(raw) == c.getString(0)) { "修订快照摘要校验失败" }
            require(base.isNotBlank()) { "此旧修订缺少已核验的基准地址，请重新读取原配置" }
            requireSnapshotBase(base)
            ConfigRevision(origin, revision, c.getString(0), raw, base)
        }
    }
    fun revisionHistory(origin: String): RevisionHistory {
        val db = readableDatabase; db.beginTransactionNonExclusive()
        try {
            val entries = db.rawQuery("SELECT revision,created FROM config_snapshots WHERE repository_id=? ORDER BY revision DESC", arrayOf(stableId(origin))).use { c -> buildList {
                while (c.moveToNext()) {
                    val revision = c.getInt(0)
                    val issue = runCatching { readSnapshot(origin, revision) ?: error("修订不存在") }.exceptionOrNull()?.message.orEmpty().take(180)
                    add(RevisionSummary(revision, c.getLong(1), issue))
                }
            } }
            return RevisionHistory(origin, activeRevision(origin), entries).also { db.setTransactionSuccessful() }
        } finally { db.endTransaction() }
    }
    fun previewRevisionRestore(origin: String, revision: Int): RevisionRestore {
        val db = readableDatabase; db.beginTransactionNonExclusive()
        try {
            val snapshot = readSnapshot(origin, revision) ?: error("此修订已不存在，请重新查看修订记录")
            val expected = repositoryDeletion(db, origin) ?: error("仓库已不存在")
            val parsed = CatalogParser.import(snapshot.raw, origin, snapshot.base)
            require(parsed.sources.isNotEmpty() || parsed.warehouses.isNotEmpty()) { "此修订没有可恢复的站点或仓库目录" }
            if (revision == activeRevision(origin)) {
                val current = sources().filter { it.origin == origin }.associateBy { it.id }
                require(current.size != parsed.sources.size || parsed.sources.any { source -> current[source.id]?.let { it.configDigest != source.configDigest || it.name != source.name } != false }) {
                    "当前来源与此修订一致，无需重新应用"
                }
            }
            val preview = parsed.copy(revisionDiff = snapshotDiff(origin, parsed.sources, compareStored = true, newWarehouses = parsed.warehouses, newRaw = snapshot.raw),
                warnings = parsed.warnings + "将修订 $revision 的内容保存为新修订；变化的动态来源需重新审核，收藏和历史保留。" +
                    if (parsed.warehouses.isNotEmpty()) listOf("${parsed.warehouses.size} 个仓库引用保留在原文中，本次不自动打开子仓。") else emptyList())
            return RevisionRestore(expected, snapshot, preview).also { db.setTransactionSuccessful() }
        } finally { db.endTransaction() }
    }
    fun restoreRevision(plan: RevisionRestore): ImportCommit {
        val db = writableDatabase; db.beginTransactionNonExclusive()
        val restored = try {
            require(repositoryDeletion(db, plan.snapshot.origin) == plan.expected && readSnapshot(plan.snapshot.origin, plan.snapshot.revision) == plan.snapshot) {
                "仓库或目标快照已变化，请重新查看修订记录"
            }
            val snapshot = plan.snapshot
            val parsed = CatalogParser.import(snapshot.raw, snapshot.origin, snapshot.base)
            val name = db.rawQuery("SELECT name FROM repositories WHERE repository_id=?", arrayOf(stableId(snapshot.origin))).use { if (it.moveToFirst()) it.getString(0) else "" }
            val result = commitImport(parsed, name, snapshot.raw)
            db.setTransactionSuccessful()
            result
        } finally { db.endTransaction() }
        invalidateRekeyedMedia()
        if (!db.inTransaction()) invalidateSourceData()
        return restored
    }
    fun snapshotDiff(origin: String, newSources: List<Source>, compareStored: Boolean = false, newWarehouses: List<Pair<String,String>>? = null, newRaw: String? = null): List<String> {
        val revision = activeRevision(origin)
        val snapshot = runCatching { readSnapshot(origin, revision) }
        val stored = sources().filter { it.origin == origin }
        if (revision == 0 && stored.isEmpty()) return listOf("首次导入此配置，保存后建立修订 1") +
            if (newWarehouses.isNullOrEmpty()) emptyList() else listOf("保存 ${newWarehouses.size} 个子仓引用，不自动合并或执行")
        val previous = snapshot.getOrNull()
        val parsed = if (compareStored) null else previous?.let { runCatching { CatalogParser.import(it.raw, origin, it.base).sources }.getOrNull() }
        val old = parsed ?: stored
        val oldById = old.associateBy { it.id }
        val newById = newSources.associateBy { it.id }
        val added = newSources.filter { it.id !in oldById }
        val removed = old.filter { it.id !in newById }
        val leftovers = stored.filter { it.id !in oldById && it.id !in newById }
        val changed = newSources.filter { new -> oldById[new.id]?.let { it.configDigest != new.configDigest || it.name != new.name } == true }
        val runtimeChanged = newSources.filter { new -> oldById[new.id]?.let { previous ->
            new.kind == 3 && previous.kind == 3 && runCatching { RuntimeReference.from(previous) != RuntimeReference.from(new) }.getOrDefault(false)
        } == true }
        fun names(rows: List<Source>) = rows.take(3).joinToString("、") { it.name } + if (rows.size > 3) " 等 ${rows.size} 个" else ""
        return buildList {
            if (newRaw != null && previous != null) {
                fun parsers(raw: String) = runCatching { org.json.JSONObject(raw).opt("parses")?.toString() }.getOrNull()
                if (parsers(previous.raw) != parsers(newRaw)) add("解析器配置已变化；保存后按新配置重新读取解析器")
            }
            if (!compareStored && revision > 0 && parsed == null) add("旧修订无法核验，以下按当前保存来源比较；恢复前需重新读取原配置")
            if (added.isNotEmpty()) add("新增站点 ${names(added)}")
            if (removed.isNotEmpty()) add("移除站点 ${names(removed)}；收藏与历史保留，原来源将失联")
            if (leftovers.isNotEmpty()) add("处理遗留站点 ${names(leftovers)}；收藏历史保留，未匹配站点将失联")
            if (changed.isNotEmpty()) add("更新站点 ${names(changed)}")
            if (runtimeChanged.isNotEmpty()) add("运行包引用已变化：${names(runtimeChanged)}；保存后需重新核查执行，旧批准不会沿用")
            if (added.isEmpty() && removed.isEmpty() && changed.isEmpty() && leftovers.isEmpty()) add(if (compareStored) "与当前保存来源相比没有站点变化" else "与上一修订相比没有站点变化")
            if (newWarehouses != null) {
                val oldLinks = previous?.let { runCatching { CatalogParser.import(it.raw, origin, it.base).warehouses }.getOrNull() }
                if (oldLinks == null && revision > 0) add("旧修订的子仓引用无法核验，请核对本次目录")
                else {
                    val additions = newWarehouses - oldLinks.orEmpty().toSet()
                    val deletions = oldLinks.orEmpty() - newWarehouses.toSet()
                    if (additions.isNotEmpty()) add("新增子仓引用 ${additions.take(3).joinToString("、") { it.first }}${if (additions.size > 3) " 等 ${additions.size} 个" else ""}")
                    if (deletions.isNotEmpty()) add("移除子仓引用 ${deletions.take(3).joinToString("、") { it.first }}；已保存的子仓资料保留")
                    if (additions.isEmpty() && deletions.isEmpty() && oldLinks.orEmpty() != newWarehouses) add("子仓列表排列已变化")
                }
            }
        }
    }
    /** Replace this repository's declared sites and snapshot in one transaction; other repositories and media records survive. */
    fun commitImport(preview: ImportResult, name: String, raw: String): ImportCommit {
        require((preview.sources.isNotEmpty() || preview.warehouses.isNotEmpty()) && preview.sources.all { it.origin == preview.origin }) { "导入来源与仓库不匹配" }
        require(raw.toByteArray().size <= 4 * 1024 * 1024) { "配置超过4 MB" }
        val db = writableDatabase
        val ownsTransaction = !db.inTransaction()
        val rekeyed = mutableSetOf<String>()
        db.beginTransactionNonExclusive()
        val result = try {
            val existing = sources().filter { it.origin == preview.origin }
            val byId = existing.associateBy { it.id }
            var invalidate = false
            val merged = preview.sources.map { source ->
                // Only the historical origin+api identity can migrate by name. Modern site keys never merge by name.
                val old = byId[source.id] ?: existing.singleOrNull { it.siteKey.isBlank() && it.kind != -1 &&
                    it.name == source.name && it.id == stableId(it.origin, it.url) && it.id !in rekeyed }
                if (old != null && old.id != source.id) { rekeySource(old.id, source.id); rekeyed += old.id }
                val same = old?.configDigest == source.configDigest
                if (old?.runtimeApproved == true && !same) invalidate = true
                source.copy(enabled = old?.enabled ?: source.enabled,
                    runtimeSha256 = if (same) old!!.runtimeSha256 else "",
                    runtimeConfigDigest = if (same) old!!.runtimeConfigDigest else "",
                    runtimeApprovedAt = if (same) old!!.runtimeApprovedAt else 0,
                    webParseApproved = same && old!!.webParseApproved,
                    siteKey = source.siteKey.ifBlank { old?.siteKey.orEmpty() })
            }
            val ids = merged.map { it.id }.toSet()
            val removed = existing.filter { it.id !in ids && it.id !in rekeyed }
            if (removed.any { it.runtimeApproved }) invalidate = true
            removed.forEach { deleteSource(it.id) }
            saveSources(merged)
            val savedName = name.ifBlank { db.rawQuery("SELECT name FROM repositories WHERE repository_id=?", arrayOf(stableId(preview.origin))).use { if (it.moveToFirst()) it.getString(0) else "" } }
            val revision = saveSnapshot(preview.origin, savedName, raw, preview.configBase)
            db.setTransactionSuccessful()
            ImportCommit(revision, removed.size, invalidate)
        } finally { db.endTransaction() }
        if (ownsTransaction) {
            invalidateSourceData()
            if (rekeyed.isNotEmpty()) invalidateRekeyedMedia()
        }
        return result
    }
    private fun repositoryDeletion(db: SQLiteDatabase, origin: String): RepositoryDeletion? {
        val sources = sources().filter { it.origin == origin }
        val snapshots = db.rawQuery("SELECT revision,digest FROM config_snapshots WHERE repository_id=? ORDER BY revision", arrayOf(stableId(origin))).use { c ->
            buildList { while (c.moveToNext()) add("${c.getInt(0)}:${c.getString(1)}") }
        }
        val revision = activeRevision(origin)
        val exists = db.rawQuery("SELECT 1 FROM repositories WHERE repository_id=?", arrayOf(stableId(origin))).use { it.moveToFirst() }
        if (sources.isEmpty() && snapshots.isEmpty() && revision == 0 && !exists) return null
        val sourceTokens = sources.sortedBy { it.id }.map { stableId(it.id, it.configDigest, it.enabled.toString(),
            it.runtimeSha256, it.runtimeConfigDigest, it.runtimeApprovedAt.toString(), it.webParseApproved.toString()) }
        return RepositoryDeletion(origin, sources.size, snapshots.size,
            stableId(origin, revision.toString(), sourceTokens.joinToString(), snapshots.joinToString()))
    }
    fun previewRepositoryDeletion(origin: String): RepositoryDeletion? {
        val db = readableDatabase; db.beginTransactionNonExclusive()
        try { return repositoryDeletion(db, origin).also { db.setTransactionSuccessful() } }
        finally { db.endTransaction() }
    }
    /** Confirmation is bound to membership, configuration and approval state; media records are retained. */
    fun deleteRepository(preview: RepositoryDeletion): List<Source> {
        val db = writableDatabase; db.beginTransactionNonExclusive()
        val deleted = try {
            require(repositoryDeletion(db, preview.origin) == preview) { "仓库已变化，请取消后重新核对删除范围" }
            val removed = sources().filter { it.origin == preview.origin }
            removed.forEach { deleteSource(it.id) }
            db.delete("config_snapshots", "repository_id=?", arrayOf(stableId(preview.origin)))
            db.delete("repositories", "repository_id=?", arrayOf(stableId(preview.origin)))
            db.setTransactionSuccessful()
            removed
        } finally { db.endTransaction() }
        if (!db.inTransaction()) invalidateSourceData()
        return deleted
    }
    // Re-key a legacy source whose id embedded the api; favorites, history and playlist references follow.
    private fun rekeySource(fromId: String, toId: String) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val payload = db.rawQuery("SELECT payload FROM sources WHERE id=?", arrayOf(fromId)).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (payload != null) {
                val moved = Source.from(JSONObject(payload)).copy(id = toId)
                db.delete("sources", "id=?", arrayOf(fromId))
                db.insertWithOnConflict("sources", null, ContentValues().apply { put("id", toId); put("payload", moved.json().toString()) }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            listOf("favorites", "history", "music").forEach { table ->
                val rows = mutableListOf<Pair<String, String>>()
                db.rawQuery("SELECT id,payload FROM $table", null).use { c -> while (c.moveToNext()) rows += c.getString(0) to c.getString(1) }
                rows.forEach { (rowId, raw) ->
                    val row = JSONObject(raw)
                    if (row.optString("sourceId") == fromId) {
                        row.put("sourceId", toId)
                        db.update(table, ContentValues().apply { put("payload", row.toString()) }, "id=?", arrayOf(rowId))
                    }
                }
            }
            val playlists = mutableListOf<Triple<String, String, Long>>()
            db.rawQuery("SELECT id,tracks,revision FROM playlists", null).use { c -> while (c.moveToNext()) playlists += Triple(c.getString(0), c.getString(1), c.getLong(2)) }
            playlists.forEach { (id, tracks, revision) ->
                val array = JSONArray(tracks)
                var changed = false
                for (index in 0 until array.length()) {
                    val track = array.optJSONObject(index) ?: continue
                    val media = track.optJSONObject("media") ?: continue
                    if (media.optString("sourceId") == fromId) { media.put("sourceId", toId); changed = true }
                }
                if (changed) db.update("playlists", ContentValues().apply { put("tracks", array.toString()); put("revision", revision + 1) }, "id=?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    private fun createMusicSession(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE music_session(id INTEGER PRIMARY KEY CHECK(id=1), queue TEXT NOT NULL, current_id TEXT NOT NULL, position INTEGER NOT NULL, repeat_mode INTEGER NOT NULL, shuffle INTEGER NOT NULL, navigation TEXT NOT NULL DEFAULT '{}')")
    }
    fun musicSession(): MusicSessionState? = readableDatabase.rawQuery("SELECT queue,current_id,position,repeat_mode,shuffle,navigation FROM music_session WHERE id=1", null).use { c ->
        if (!c.moveToFirst()) null else MusicSessionState.from(c.getString(0), c.getString(1), c.getLong(2), c.getInt(3), c.getInt(4) != 0, c.getString(5))
    }
    fun saveMusicSession(state: MusicSessionState) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            // Progress changes do not rewrite a potentially large playlist.
            val existing = db.rawQuery("SELECT queue,navigation FROM music_session WHERE id=1", null).use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null }
            val queue = state.queueJson()
            val navigation = state.navigation.json()
            val values = ContentValues().apply {
                put("current_id", state.currentId); put("position", state.position.coerceAtLeast(0))
                put("repeat_mode", state.repeatMode); put("shuffle", if (state.shuffle) 1 else 0)
            }
            if (existing == null) {
                values.put("id", 1); values.put("queue", queue); values.put("navigation", navigation)
                db.insertOrThrow("music_session", null, values)
            } else {
                if (existing.first != queue) values.put("queue", queue)
                if (existing.second != navigation) values.put("navigation", navigation)
                db.update("music_session", values, "id=1", null)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun sources(): List<Source> = readableDatabase.rawQuery("SELECT payload FROM sources ORDER BY rowid", null).use { c ->
        buildList { while (c.moveToNext()) add(Source.from(JSONObject(c.getString(0)))) }
    }
    /** Upgrade default: most recently imported repository still containing sources, then legacy origin. */
    fun preferredRepository(choices: List<RepositoryChoice> = repositoryChoices()): String? =
        choices.firstOrNull { it.sources > 0 }?.origin ?: choices.firstOrNull()?.origin

    fun repositoryChoices(sources: List<Source> = sources()): List<RepositoryChoice> {
        val counts = sources.groupingBy { it.origin }.eachCount()
        val choices = linkedMapOf<String, RepositoryChoice>()
        readableDatabase.rawQuery("SELECT r.origin,r.active_revision,s.digest FROM repositories r LEFT JOIN config_snapshots s ON s.repository_id=r.repository_id AND s.revision=r.active_revision ORDER BY r.updated DESC,r.repository_id", null).use { cursor ->
            while (cursor.moveToNext()) {
                val origin = cursor.getString(0)
                val revision = cursor.getInt(1)
                val key = stableId(origin, revision.toString(), cursor.getString(2).orEmpty())
                // The count is list metadata only. Opening a directory always revalidates its snapshot.
                val children = warehouseCounts.get(key) ?: runCatching {
                    readSnapshot(origin, revision)?.let { CatalogParser.import(it.raw, origin, it.base).warehouses.size } ?: 0
                }.getOrDefault(0).also { warehouseCounts.put(key, it) }
                choices[origin] = RepositoryChoice(origin, counts[origin] ?: 0, revision, children)
            }
        }
        counts.forEach { (origin, count) -> if (origin !in choices) choices[origin] = RepositoryChoice(origin, count, 0) }
        return choices.values.toList()
    }
    fun source(id: String): Source? = readableDatabase.rawQuery("SELECT payload FROM sources WHERE id=?", arrayOf(id)).use { c ->
        if (c.moveToFirst()) Source.from(JSONObject(c.getString(0))) else null
    }
    fun saveSources(sources: List<Source>) {
        if (sources.isEmpty()) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            sources.forEach { source ->
                db.insertWithOnConflict("sources", null, ContentValues().apply {
                    put("id", source.id); put("payload", source.json().toString())
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (!db.inTransaction()) invalidateSourceData()
    }
    fun deleteSource(id: String) {
        val db = writableDatabase
        if (db.delete("sources", "id=?", arrayOf(id)) > 0 && !db.inTransaction()) invalidateSourceData()
    }
    /** Read/validate/write one source atomically, preserving concurrent config and health changes. */
    internal fun updateSource(id: String, transform: (Source) -> Source?): Source? {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        val changed: Boolean
        val result = try {
            val current = source(id) ?: return null
            val updated = transform(current) ?: return null
            require(updated.id == id) { "站点身份不能在更新中改变" }
            changed = updated != current
            if (changed) db.update("sources", ContentValues().apply { put("payload", updated.json().toString()) }, "id=?", arrayOf(id))
            db.setTransactionSuccessful()
            updated
        } finally { db.endTransaction() }
        if (changed && !db.inTransaction()) invalidateSourceData()
        return result
    }
    /** 单事务批量批准共用同一运行包 SHA-256 的多个动态来源，核对配置摘要未变更后原子提交。 */
    internal fun approveSourcesBatch(expected: List<Source>, sha256: String, approvedAt: Long = System.currentTimeMillis()): Int {
        if (expected.isEmpty()) return 0
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "运行包摘要无效" }
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        val updatedCount = try {
            var count = 0
            for (item in expected) {
                val current = source(item.id) ?: continue
                if (current.kind != 3 || current.configDigest != item.configDigest) continue
                val updated = current.copy(
                    runtimeSha256 = sha256,
                    runtimeConfigDigest = current.configDigest,
                    runtimeApprovedAt = approvedAt,
                )
                if (updated != current) {
                    db.update("sources", ContentValues().apply { put("payload", updated.json().toString()) }, "id=?", arrayOf(current.id))
                    count++
                }
            }
            db.setTransactionSuccessful()
            count
        } finally { db.endTransaction() }
        if (updatedCount > 0 && !db.inTransaction()) invalidateSourceData()
        return updatedCount
    }
    /** One transaction, compare config/approval/enabled snapshots before changing flags. */
    fun setSourcesEnabled(expected: List<Source>, enabled: Boolean): List<Source> {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        val changed = try {
            val changed = expected.distinctBy { it.id }.mapNotNull { prior ->
                val current = source(prior.id) ?: return@mapNotNull null
                if (current.configDigest != prior.configDigest || current.runtimeSha256 != prior.runtimeSha256 ||
                    current.runtimeApprovedAt != prior.runtimeApprovedAt || current.enabled != prior.enabled || current.enabled == enabled) return@mapNotNull null
                current.copy(enabled = enabled).also { updated ->
                    db.update("sources", ContentValues().apply { put("payload", updated.json().toString()) }, "id=?", arrayOf(updated.id))
                    if (!enabled) recordBatchUndo(db, updated) else db.delete("source_batch_undo", "id=?", arrayOf(updated.id))
                }
            }
            db.setTransactionSuccessful()
            changed
        } finally { db.endTransaction() }
        if (changed.isNotEmpty() && !db.inTransaction()) invalidateSourceData()
        return changed
    }
    fun updateSourceHealth(expected: Source, health: String): Source? = updateSource(expected.id) { source ->
        if (source.configDigest != expected.configDigest || source.runtimeSha256 != expected.runtimeSha256 || source.runtimeApprovedAt != expected.runtimeApprovedAt) null
        else source.copy(health = health, checkedAt = System.currentTimeMillis())
    }
    fun favorites(): List<Media> = mediaRows("favorites", "updated DESC, rowid ASC")
    fun music(): List<Media> = mediaRows("music", "rowid DESC")
    private fun mediaRows(table: String, order: String): List<Media> = readableDatabase.rawQuery("SELECT payload FROM $table ORDER BY $order", null).use { c ->
        buildList { while (c.moveToNext()) add(Media.from(JSONObject(c.getString(0)))) }
    }
    fun saveMusic(media: List<Media>) {
        if (media.isEmpty()) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            media.forEach { db.insertWithOnConflict("music", null, ContentValues().apply {
                put("id", it.id); put("payload", it.json().toString())
            }, SQLiteDatabase.CONFLICT_REPLACE) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        musicChanges.incrementAndGet()
    }
    fun favorite(media: Media, enabled: Boolean) {
        writeFavorite(writableDatabase, media, enabled)
        personalChanges.update { it.copy(favorites = it.favorites + 1) }
    }
    private fun writeFavorite(db: SQLiteDatabase, media: Media, enabled: Boolean) {
        if (!enabled) db.delete("favorites", "id=?", arrayOf(media.id))
        else db.insertWithOnConflict("favorites", null, ContentValues().apply {
            put("id", media.id); put("payload", media.json().toString()); put("updated", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
    /** Toggle the stored value atomically; the displayed list may still be awaiting a refresh. */
    fun toggleFavorite(media: Media) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val selected = db.rawQuery("SELECT 1 FROM favorites WHERE id=?", arrayOf(media.id)).use { it.moveToFirst() }
            writeFavorite(db, media, !selected)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        personalChanges.update { it.copy(favorites = it.favorites + 1) }
    }
    fun history(): List<History> = readableDatabase.rawQuery("SELECT payload,episode,position,duration,updated,line FROM history ORDER BY updated DESC, rowid ASC LIMIT 200", null).use { c ->
        buildList { while (c.moveToNext()) add(History(Media.from(JSONObject(c.getString(0))), c.getString(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getString(5))) }
    }
    fun history(mediaId: String): History? = readableDatabase.rawQuery(
        "SELECT payload,episode,position,duration,updated,line FROM history WHERE id=?", arrayOf(mediaId)
    ).use { c -> if (c.moveToFirst()) History(Media.from(JSONObject(c.getString(0))), c.getString(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getString(5)) else null }
    fun saveHistory(media: Media, episode: String, position: Long, duration: Long, line: String = "") {
        if (position < 0) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
        val knownDuration = if (duration > 0) duration else db.rawQuery("SELECT duration FROM history WHERE id=? AND episode=? AND line=?", arrayOf(media.id, episode, line)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }
        db.insertWithOnConflict("history", null, ContentValues().apply {
            put("id", media.id); put("payload", media.json().toString()); put("episode", episode)
            put("line", line)
            put("position", position); put("duration", knownDuration.coerceAtLeast(0)); put("updated", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        personalChanges.update { it.copy(history = it.history + 1) }
    }
    fun deleteHistory(id: String) {
        if (writableDatabase.delete("history", "id=?", arrayOf(id)) > 0) {
            personalChanges.update { it.copy(history = it.history + 1) }
        }
    }
    internal fun deleteFavorites(ids: List<String>) {
        if (deletePersonalRows("favorites", ids)) personalChanges.update { it.copy(favorites = it.favorites + 1) }
    }
    internal fun deleteHistories(ids: List<String>) {
        if (deletePersonalRows("history", ids)) personalChanges.update { it.copy(history = it.history + 1) }
    }
    private fun deletePersonalRows(table: String, ids: List<String>): Boolean {
        if (ids.isEmpty()) return false
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        val deleted = try {
            // Keep each statement below the bind limit on older Android SQLite versions.
            val count = ids.asSequence().distinct().chunked(500).sumOf { batch ->
                val placeholders = batch.joinToString(",") { "?" }
                db.delete(table, "id IN ($placeholders)", batch.toTypedArray())
            }
            db.setTransactionSuccessful()
            count
        } finally { db.endTransaction() }
        return deleted > 0
    }
    fun rememberSearch(term: String) {
        writableDatabase.insertWithOnConflict("search", null, ContentValues().apply {
            put("term", term); put("updated", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
        personalChanges.update { it.copy(searches = it.searches + 1) }
    }
    fun searches(): List<String> = readableDatabase.rawQuery("SELECT term FROM search ORDER BY updated DESC LIMIT 20", null).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0)) }
    }
}
