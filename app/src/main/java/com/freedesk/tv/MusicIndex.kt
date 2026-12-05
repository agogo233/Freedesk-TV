package com.freedesk.tv

import android.content.ContentValues
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal data class IndexedSong(val media: Media, val available: Boolean, val path: String, val addedAt: Long = 0)
internal data class IndexedGroup(val name: String, val secondary: String, val year: Int, val count: Int, val locationId: String = "")
internal data class MusicScan(val id: String, val locationId: String, val scope: String, val revision: Long, val status: String,
                             val visited: Int = 0, val processed: Int = 0, val failed: Int = 0)

internal class MusicIndex(private val store: LibraryStore) {
    fun begin(location: MusicLocation, scope: String): MusicScan {
        require(scope.isEmpty() || scope.split('/').none { it.isBlank() || it in setOf(".", "..") || '\\' in it || '\u0000' in it }) { "索引范围无效" }
        val run = MusicScan(UUID.randomUUID().toString(), location.id, scope, location.revision, "running")
        store.writableDatabase.insertOrThrow("music_scans", null, ContentValues().apply {
            put("id", run.id); put("location_id", run.locationId); put("scope", scope); put("revision", run.revision); put("status", run.status); put("updated", System.currentTimeMillis())
        })
        return run
    }
    fun stage(run: MusicScan, songs: List<Pair<String, Media>>) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            require(db.rawQuery("SELECT status FROM music_scans WHERE id=?", arrayOf(run.id)).use { it.moveToFirst() && it.getString(0) == "running" }) { "索引任务已结束" }
            songs.forEach { (path, media) ->
                require(media.sourceId == run.locationId && inScope(path, run.scope)) { "索引条目超出扫描范围" }
                db.insertWithOnConflict("music_scan_items", null, ContentValues().apply { put("run_id", run.id); put("path", path); put("title", media.title); put("payload", media.json().toString()) }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun progress(run: MusicScan) { store.writableDatabase.update("music_scans", ContentValues().apply {
        put("status", run.status); put("visited", run.visited); put("processed", run.processed); put("failed", run.failed); put("updated", System.currentTimeMillis())
    }, "id=?", arrayOf(run.id)) }
    fun finish(run: MusicScan, publish: Boolean) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val current = db.rawQuery("SELECT revision,enabled,name FROM music_locations WHERE id=?", arrayOf(run.locationId)).use { c -> if (c.moveToFirst()) Triple(c.getLong(0), c.getInt(1), c.getString(2)) else null }
            val exists = db.rawQuery("SELECT status FROM music_scans WHERE id=?", arrayOf(run.id)).use { it.moveToFirst() && it.getString(0) in setOf("running", "cancelling") }
            val valid = exists && current != null && current.first == run.revision && current.second != 0
            val status = if (publish && !valid) "changed" else run.status
            if (publish && valid) {
                if (run.status == "complete") {
                    // Only a fully visited scope can mark missing files. Substring avoids LIKE wildcard paths.
                    db.execSQL("UPDATE music_tracks SET available=0 WHERE location_id=? AND (?='' OR path=? OR substr(path,1,length(?)+1)=?||'/')", arrayOf(run.locationId, run.scope, run.scope, run.scope, run.scope))
                }
                db.rawQuery("SELECT path,title,payload FROM music_scan_items WHERE run_id=?", arrayOf(run.id)).use { cursor ->
                    while (cursor.moveToNext()) {
                        val path = cursor.getString(0)
                        val media = Media.from(JSONObject(cursor.getString(2)))
                        val oldId = db.rawQuery("SELECT id,added_at FROM music_tracks WHERE location_id=? AND path=?", arrayOf(run.locationId, path)).use { c -> if (c.moveToFirst()) c.getString(0) to c.getLong(1) else null }
                        db.insertWithOnConflict("music_tracks", null, ContentValues().apply {
                            put("id", oldId?.first ?: media.id); put("added_at", oldId?.second ?: System.currentTimeMillis()); put("location_id", run.locationId); put("path", path); put("title", cursor.getString(1))
                            put("location_name", current!!.third)
                            put("payload", media.copy(id = oldId?.first ?: media.id).json().toString()); put("available", 1); put("generation", run.id)
                            put("artist", media.artist); put("album", media.album); put("album_artist", media.albumArtist); put("duration", media.durationMs)
                            put("disc", media.discNumber); put("track", media.trackNumber); put("year", media.year); put("format", media.format)
                        }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
            }
            progress(run.copy(status = status))
            db.delete("music_scan_items", "run_id=?", arrayOf(run.id))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun latest(locationId: String): MusicScan? = store.readableDatabase.rawQuery("SELECT id,scope,revision,status,visited,processed,failed FROM music_scans WHERE location_id=? ORDER BY updated DESC,rowid DESC LIMIT 1", arrayOf(locationId)).use { c ->
        if (!c.moveToFirst()) null else MusicScan(c.getString(0), locationId, c.getString(1), c.getLong(2), c.getString(3), c.getInt(4), c.getInt(5), c.getInt(6))
    }
    fun count(locationId: String): Int = store.readableDatabase.rawQuery("SELECT count(*) FROM music_tracks WHERE (?='*' OR location_id=?)", arrayOf(locationId, locationId)).use { it.moveToFirst(); it.getInt(0) }
    fun locations(): List<Pair<String, String>> = store.readableDatabase.rawQuery("SELECT DISTINCT t.location_id,coalesce(l.name,'失联 · '||t.location_name) FROM music_tracks t LEFT JOIN music_locations l ON l.id=t.location_id ORDER BY 2", null).use { c ->
        buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
    }
    fun page(locationId: String, query: String = "", offset: Int = 0, descending: Boolean = false, onlyAvailable: Boolean = false,
             artist: String? = null, album: String? = null, albumArtist: String = "", albumYear: Int = 0, sort: String = "title", albumLocation: String? = null): List<IndexedSong> {
        require(offset >= 0)
        require(album == null || locationId != "*" || !albumLocation.isNullOrBlank()) { "跨位置专辑必须指定所属来源" }
        val direction = if (descending) "DESC" else "ASC"
        val order = when (sort) {
            "added" -> "CASE WHEN added_at=0 THEN 1 ELSE 0 END ASC,added_at $direction,id $direction"
            "artist" -> "artist COLLATE NOCASE $direction,location_id $direction,album COLLATE NOCASE $direction,album_artist $direction,year $direction,disc $direction,track $direction,path COLLATE NOCASE $direction,path $direction,id $direction"
            "album" -> "album COLLATE NOCASE $direction,location_id $direction,album_artist $direction,year $direction,disc $direction,track $direction,path COLLATE NOCASE $direction,path $direction,id $direction"
            else -> "title COLLATE NOCASE $direction,id $direction"
        }
        val artistFilter = artist.orEmpty(); val albumFilter = album.orEmpty()
        return store.readableDatabase.rawQuery("SELECT payload,available,path,added_at FROM music_tracks WHERE (?='*' OR location_id=?) AND (?='' OR instr(lower(title),lower(?))>0 OR instr(lower(artist),lower(?))>0 OR instr(lower(album),lower(?))>0) AND (?='0' OR available=1) AND (?='0' OR artist=?) AND (?='0' OR (album=? AND album_artist=? AND year=?)) AND (?='' OR location_id=?) ORDER BY $order LIMIT 100 OFFSET ?",
            arrayOf(locationId, locationId, query, query, query, query, if (onlyAvailable) "1" else "0", if (artist == null) "0" else "1", artistFilter,
                if (album == null) "0" else "1", albumFilter, albumArtist, albumYear.toString(), albumLocation.orEmpty(), albumLocation.orEmpty(), offset.toString())).use { c -> buildList { while (c.moveToNext()) add(IndexedSong(Media.from(JSONObject(c.getString(0))), c.getInt(1) != 0, c.getString(2), c.getLong(3))) } }
    }
    private fun groupQuery(locationId: String, field: String, query: String, onlyAvailable: Boolean): Pair<String, Array<String>> {
        val columns = when (field) { "artist" -> "artist,'' AS secondary,0 AS group_year"; "album" -> "album,album_artist AS secondary,year AS group_year"; else -> error("分组字段无效") }
        val source = if (field == "album") "location_id" else "''"
        val nonEmpty = if (field == "album") "album<>''" else "1=1"
        val primary = if (field == "artist") "artist" else "album"
        return "SELECT $columns,count(*),$source AS group_location FROM music_tracks WHERE (?='*' OR location_id=?) AND $nonEmpty AND (?='' OR instr(lower(title),lower(?))>0 OR instr(lower(artist),lower(?))>0 OR instr(lower(album),lower(?))>0) AND (?='0' OR available=1) GROUP BY $primary,secondary,group_year,group_location" to
            arrayOf(locationId, locationId, query, query, query, query, if (onlyAvailable) "1" else "0")
    }
    fun groups(locationId: String, field: String, query: String = "", descending: Boolean = false, onlyAvailable: Boolean = false, offset: Int = 0): List<IndexedGroup> {
        require(offset >= 0)
        val (sql, args) = groupQuery(locationId, field, query, onlyAvailable)
        val direction = if (descending) "DESC" else "ASC"
        val primary = if (field == "artist") "artist" else "album"
        return store.readableDatabase.rawQuery("$sql ORDER BY $primary COLLATE NOCASE $direction,secondary COLLATE NOCASE $direction,group_year $direction,$primary $direction,secondary $direction,group_location $direction LIMIT 100 OFFSET ?",
            args + offset.toString()).use { c -> buildList { while (c.moveToNext()) add(IndexedGroup(c.getString(0), c.getString(1), c.getInt(2), c.getInt(3), c.getString(4))) } }
    }
    fun groupCount(locationId: String, field: String, query: String = "", onlyAvailable: Boolean = false): Int {
        val (sql, args) = groupQuery(locationId, field, query, onlyAvailable)
        return store.readableDatabase.rawQuery("SELECT count(*) FROM ($sql)", args).use { it.moveToFirst(); it.getInt(0) }
    }
    fun clear(locationId: String) {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM music_scan_items WHERE run_id IN (SELECT id FROM music_scans WHERE location_id=?)", arrayOf(locationId))
            db.delete("music_scans", "location_id=?", arrayOf(locationId)); db.delete("music_tracks", "location_id=?", arrayOf(locationId))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    fun interruptAbandoned() {
        val db = store.writableDatabase
        db.beginTransaction()
        try { db.execSQL("UPDATE music_scans SET status='interrupted' WHERE status IN ('running','cancelling')"); db.delete("music_scan_items", null, null); db.setTransactionSuccessful() }
        finally { db.endTransaction() }
    }
    private fun inScope(path: String, scope: String) = path.isNotBlank() && path.split('/').none { it.isBlank() || it in setOf(".", "..") || '\\' in it || '\u0000' in it } &&
        (scope.isBlank() || path == scope || path.startsWith("$scope/"))
}

internal class MusicIndexer(private val context: Context) {
    private val store = (context.applicationContext as FreedeskApplication).library
    private val locations = MusicLocations(context)
    val index = MusicIndex(store)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow<MusicScan?>(null)
    val state = mutable.asStateFlow()
    private val connection = AtomicReference<NasConnection?>()
    private var task: Job? = null
    private val initialization = scope.async { index.interruptAbandoned() }
    @Synchronized fun start(locationId: String, directory: String = "") {
        require(task?.isCompleted != false) { "已有索引任务，请先取消或等待完成" }
        task = scope.launch {
            var cleanupRun: MusicScan? = null
            try {
                initialization.await()
                val location = locations.get(locationId)
                require(location.enabled) { "音乐位置已断开，请在位置管理中重新连接" }
                if (location.kind != "saf") {
                    val credentials = locations.settings(locationId, requireEnabled = true).load() ?: error("音乐位置未保存连接")
                    if (location.root.isBlank()) {
                        require(location.legacy) { "请先在连接设置中确认根目录" }
                        locations.settings(locationId).save(credentials)
                    }
                }
                val connected = locations.get(locationId)
                require(connected.root.isNotBlank() && connected.enabled) { "音乐位置尚未连接" }
                var run = index.begin(connected, directory); cleanupRun = run; mutable.value = run
                val todo = java.util.ArrayDeque<Pair<String, Int>>().apply { add(directory to 0) }
                val visited = hashSetOf<String>()
                fun enqueue(path: String, depth: Int) {
                    if (todo.size + visited.size < 10000 && depth <= 32) todo.add(path to depth)
                    else run = run.copy(failed = run.failed + 1)
                }
                if (connected.kind == "smb") connection.set(NasConnection(locations.settings(locationId, "smb", requireEnabled = true).load() ?: error("音乐位置未保存连接")))
                while (todo.isNotEmpty()) {
                    ensureActive()
                    require(locations.get(locationId) == connected) { "音乐位置已改变" }
                    val (path, depth) = todo.removeFirst()
                    if (!visited.add(path)) continue
                    if (visited.size > 10000 || depth > 32) { run = run.copy(failed = run.failed + 1); continue }
                    try {
                        val songs = mutableListOf<Pair<String, Media>>()
                        suspend fun addFile(relative: String, url: String, name: String, revision: String) {
                            ensureActive()
                            if (isCueFile(name)) {
                                try {
                                    val segments = CueRepository.remote(context, locationId, url)
                                    require(run.processed + songs.size + segments.size <= 100000) { "曲库超过限制" }
                                    songs += segments.map { "$relative/#track-${it.trackNumber}-${it.id}" to it }
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { run = run.copy(failed = run.failed + 1) }
                            } else if (isMusicFile(name)) {
                                require(run.processed + songs.size < 100000) { "曲库超过限制" }
                                songs += relative to MusicMetadataReader.read(context, connected, relative, url, name, revision)
                            }
                        }
                        if (connected.kind == "saf") {
                            val folders = LocalFolders(context)
                            val current = if (path.isBlank()) connected.root else connected.resolve(path)
                            val entries = folders.list(connected.root, current, includeAssets = true)
                            require(entries.size <= 5000) { "目录过大" }
                            for (entry in entries) {
                                val relative = listOf(path, entry.name).filter(String::isNotBlank).joinToString("/")
                                if (entry.directory) enqueue(relative, depth + 1)
                                else addFile(relative, entry.uri, entry.name, entry.revision)
                            }
                        } else if (connected.kind == "smb") {
                            val root = NasLocation.parse(connected.root)
                            val target = if (path.isBlank()) root else NasLocation.parse(connected.resolve(path))
                            val entries = connection.get()!!.list(target)
                            require(entries.size <= 5000) { "目录过大" }
                            for (entry in entries) {
                                val relative = listOf(path, entry.name).filter(String::isNotBlank).joinToString("/")
                                if (entry.directory) enqueue(relative, depth + 1)
                                else addFile(relative, entry.location.url(), entry.name, entry.revision)
                            }
                        } else {
                            val credentials = locations.settings(locationId, "webdav", requireEnabled = true).load() ?: error("音乐位置未保存连接")
                            val target = WebDav.location(if (path.isBlank()) connected.root else connected.resolve(path).removePrefix("webdav+").trimEnd('/') + "/")
                            for (entry in WebDav.list(credentials, target)) {
                                val relative = entry.uri.path.removePrefix(WebDav.location(connected.root).path.trimEnd('/')).trim('/')
                                if (entry.directory) enqueue(relative, depth + 1)
                                else addFile(relative, WebDav.mediaUrl(entry.uri), entry.name, entry.revision)
                            }
                        }
                        require(run.processed + songs.size <= 100000) { "曲库超过 100000 首，请选择较小范围" }
                        songs.chunked(100).forEach { batch -> ensureActive(); index.stage(run, batch); delay(10) }
                        run = run.copy(processed = run.processed + songs.size)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { run = run.copy(failed = run.failed + 1) }
                    run = run.copy(visited = run.visited + 1); cleanupRun = run; index.progress(run); mutable.value = run
                    delay(50) // One directory at a time; leave network and CPU time for foreground playback.
                }
                ensureActive()
                run = run.copy(status = if (run.failed == 0) "complete" else "partial")
                index.finish(run, publish = true); mutable.value = index.latest(locationId)
            } catch (cancelled: CancellationException) {
                cleanupRun?.let { index.finish(it.copy(status = "cancelled"), publish = false); mutable.value = index.latest(locationId) }
                throw cancelled
            } catch (_: Exception) {
                cleanupRun?.let { index.finish(it.copy(status = "failed"), publish = false); mutable.value = index.latest(locationId) }
                    ?: run { mutable.value = MusicScan("", locationId, directory, 0, "failed") }
            } finally { connection.getAndSet(null)?.close() }
        }
    }
    @Synchronized fun cancel(locationId: String) {
        if (mutable.value?.locationId != locationId || task?.isCompleted != false) return
        task?.cancel()
        connection.getAndSet(null)?.let { active -> scope.launch { active.close() } }
    }
    fun running(locationId: String) = mutable.value?.locationId == locationId && task?.isCompleted == false
}
