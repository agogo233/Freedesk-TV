package com.freedesk.tv

import android.content.ContentValues
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI

data class MigrationPreview(val schemaVersion: Int, val exportedAt: Long, val favorites: Int, val history: Int,
                                     val playlists: Int, val sources: Int, val searches: Int, val warnings: List<String>)

/**
 * Cross-install migration package: favorites, history, playlists, source configs and search terms.
 * Windows paths, UNC, credentials, executable approvals and caches are deliberately not migrated.
 */
internal object Migration {
    const val SCHEMA = 2

    /** Also normalizes the original schema-1 raw exports; invoked BEFORE any database writes. */
    internal fun prepare(text: String): JSONObject {
        require(text.toByteArray().size <= 8 * 1024 * 1024) { "迁移包超过 8 MiB" }
        val root = runCatching { JSONObject(text) }.getOrElse { throw IllegalArgumentException("不是有效的迁移 JSON 文件") }
        require(root.optInt("schemaVersion", -1) in 1..SCHEMA) { "迁移包 schemaVersion 不受支持" }
        fun array(key: String): JSONArray = if (!root.has(key)) JSONArray() else root.getJSONArray(key).also {
            require(it.length() <= 10000) { "迁移条目超过上限" }
        }
        fun payload(row: JSONObject) = if (!row.has("payload")) row else when (val raw = row.get("payload")) {
            is JSONObject -> raw
            is String -> JSONObject(raw)
            else -> error("迁移记录内容类型无效")
        }
        for (key in listOf("favorites", "history", "sources")) {
            val input = array(key); val output = JSONArray(); val ids = mutableSetOf<String>()
            for (i in 0 until input.length()) {
                val row = input.getJSONObject(i)
                val data = if (key == "sources") {
                    val source = Source.from(payload(row))
                    Source(source.id, source.name, if (source.url.startsWith("csp_") || source.url.startsWith("class:")) source.url else publicUrl(source.url),
                        source.kind, enabled = false, origin = publicUrl(source.origin), configBase = publicUrl(source.configBase),
                        epgUrl = publicUrl(source.epgUrl), siteKey = source.siteKey, health = "迁入来源待重新配置与核查").json()
                } else portableMedia(payload(row))
                val id = data.getString("id")
                require(id.length in 1..500 && ids.add(id)) { "迁移记录身份无效或重复" }
                if (row.has("payload") && row.has("id")) require(row.getString("id") == id) { "迁移内外身份不一致" }
                val normalized = JSONObject().put("id", id).put("payload", data).put("updated", row.optLong("updated").coerceAtLeast(0))
                if (key == "history") {
                    require(row.optLong("position") >= 0 && row.optLong("duration") >= 0) { "历史时间无效" }
                    normalized.put("episode", row.optString("episode")).put("line", row.optString("line"))
                        .put("position", row.optLong("position")).put("duration", row.optLong("duration"))
                }
                output.put(normalized)
            }
            root.put(key, output)
        }
        val playlists = array("playlists"); val normalizedPlaylists = JSONArray(); val playlistIds = mutableSetOf<String>(); val names = mutableSetOf<String>()
        for (i in 0 until playlists.length()) {
            val row = playlists.getJSONObject(i); val name = row.getString("name").trim()
            require(row.getString("id").length in 1..500 && playlistIds.add(row.getString("id"))) { "歌单身份无效或重复" }
            require(name.length in 1..80 && name.none(Char::isISOControl)) { "歌单名称无效" }
            require(names.add(name.map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString(""))) { "迁移包包含同名歌单" }
            row.put("name", name)
            val tracks = when (val raw = row.get("tracks")) { is JSONArray -> raw; is String -> JSONArray(raw); else -> error("歌单曲目格式无效") }
            require(tracks.length() <= 5000) { "歌单超过 5000 项" }; val trackIds = mutableSetOf<String>(); val normalizedTracks = JSONArray()
            for (j in 0 until tracks.length()) {
                val item = tracks.getJSONObject(j); val media = portableMedia(item.getJSONObject("media"))
                require(item.getString("id").isNotBlank() && trackIds.add(item.getString("id")) && media.getString("domain") == "music") { "歌单曲目身份或类型无效" }
                normalizedTracks.put(JSONObject().put("id", item.getString("id")).put("media", media))
            }
            normalizedPlaylists.put(JSONObject().put("id", row.getString("id")).put("name", name)
                .put("tracks", normalizedTracks).put("revision", row.optLong("revision").coerceAtLeast(0)))
        }
        root.put("playlists", normalizedPlaylists)
        val searches = array("searches")
        for (i in 0 until searches.length()) require(searches.getString(i).length in 1..300 && searches.getString(i).none(Char::isISOControl)) { "搜索词无效" }
        root.put("searches", JSONArray(searches.let { (0 until it.length()).map(it::getString).distinct() }))
        val skipMemories = JSONArray()
        val rawSkips = root.optJSONArray("skipMemories")
        if (rawSkips != null) {
            for (i in 0 until minOf(rawSkips.length(), 500)) {
                val item = rawSkips.optJSONObject(i) ?: continue
                val key = item.optString("key").trim()
                val title = item.optString("title").trim()
                if (key.isEmpty() && title.isEmpty()) continue
                skipMemories.put(
                    JSONObject()
                        .put("key", key.ifBlank { SourceSearchScheduler.skipMemoryKey(title) })
                        .put("title", title.ifBlank { key })
                        .put("introMs", item.optLong("introMs", 0L).coerceIn(0L, 15 * 60_000L))
                        .put("outroMs", item.optLong("outroMs", 0L).coerceIn(0L, 15 * 60_000L))
                        .put("enabled", item.optBoolean("enabled", true))
                        .put("updatedAt", item.optLong("updatedAt", 0L).coerceAtLeast(0L))
                )
            }
        }
        require(listOf("favorites", "history", "sources", "playlists", "searches").any { root.getJSONArray(it).length() > 0 } || skipMemories.length() > 0) { "迁移包没有任何可恢复的数据" }
        // Do not re-export unknown top-level extensions from an untrusted package.
        return JSONObject().put("schemaVersion", SCHEMA).put("app", "Freedesk-TV").put("exportedAt", root.optLong("exportedAt")).apply {
            listOf("favorites", "history", "sources", "playlists", "searches").forEach { put(it, root.getJSONArray(it)) }
            if (skipMemories.length() > 0) put("skipMemories", skipMemories)
        }
    }
    private fun publicUrl(value: String): String = runCatching {
        val uri = URI(value); require(uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank())
        URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toASCIIString()
    }.getOrDefault("")
    private fun portableMedia(data: JSONObject): JSONObject {
        val media = Media.from(data)
        return media.copy(remoteId = media.remoteId.takeUnless { it.contains(':') || it.startsWith('/') || it.startsWith('\\') }.orEmpty(),
            poster = publicUrl(media.poster), musicDirectory = "", fileRevision = "", segment = null,
            lines = media.lines.map { line -> line.copy(episodes = line.episodes.map { it.copy(url = "") }) }).json()
    }

    fun export(context: Context): String = export((context.applicationContext as FreedeskApplication).library)
    internal fun export(store: LibraryStore): String {
        val db = store.readableDatabase
        db.beginTransactionNonExclusive()
        try {
        val favorites = payloads(db, "favorites")
        val history = db.rawQuery("SELECT payload,episode,position,duration,updated,line FROM history", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(JSONObject().put("payload", JSONObject(cursor.getString(0)))
                    .put("episode", cursor.getString(1)).put("position", cursor.getLong(2))
                    .put("duration", cursor.getLong(3)).put("updated", cursor.getLong(4)).put("line", cursor.getString(5)))
            }
        }
        val playlists = db.rawQuery("SELECT id,name,tracks,revision FROM playlists", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(JSONObject().put("id", cursor.getString(0)).put("name", cursor.getString(1))
                    .put("tracks", JSONArray(cursor.getString(2))).put("revision", cursor.getLong(3)))
            }
        }
        val sources = payloads(db, "sources")
        val searches = db.rawQuery("SELECT term FROM search", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        val skips = JSONArray().apply {
            SkipMemoryStore.all().forEach { m ->
                put(JSONObject().put("key", m.titleKey).put("title", m.displayTitle)
                    .put("introMs", m.introMs).put("outroMs", m.outroMs)
                    .put("enabled", m.enabled).put("updatedAt", m.updatedAt))
            }
        }
        return prepare(JSONObject().put("schemaVersion", SCHEMA).put("app", "Freedesk-TV")
            .put("exportedAt", System.currentTimeMillis())
            .put("favorites", JSONArray(favorites)).put("history", JSONArray(history))
            .put("playlists", JSONArray(playlists)).put("sources", JSONArray(sources))
            .put("searches", JSONArray(searches))
            .put("skipMemories", skips).toString()).toString(2)
        } finally { db.endTransaction() }
    }

    fun preview(text: String): MigrationPreview {
        val root = prepare(text)
        val version = root.optInt("schemaVersion", -1)
        require(version in 1..SCHEMA) { "迁移包 schemaVersion 不受支持（当前支持 1..$SCHEMA）" }
        val favorites = root.optJSONArray("favorites").objects()
        val history = root.optJSONArray("history").objects()
        val playlists = root.optJSONArray("playlists").objects()
        val sources = root.optJSONArray("sources").objects()
        val searches = root.strings("searches")
        require(favorites.isNotEmpty() || history.isNotEmpty() || playlists.isNotEmpty() || sources.isNotEmpty() || searches.isNotEmpty()) { "迁移包没有任何可恢复的数据" }
        val warnings = buildList {
            if (version < SCHEMA) add("迁移包来自旧版本，已按兼容方式读取")
            add("不迁移凭证、执行批准、请求头、配置扩展、地址参数或临时播放URL；迁入来源默认停用，需重新配置／导入与审核")
            add("只合并包内资料，不清空其他记录；同身份或同名歌单按所选冲突规则处理")
            add("音乐文件位置变化将标为失联，可在音乐位置管理中重绑；来源需要重新预检与批准")
        }
        return MigrationPreview(version, root.optLong("exportedAt"), favorites.size, history.size, playlists.size, sources.size, searches.size, warnings)
    }

    // The affected tables and their private backup are read under the same write transaction.
    fun apply(context: Context, text: String, replaceConflicts: Boolean = false): String =
        apply((context.applicationContext as FreedeskApplication).library, File(context.filesDir, "migration-backups"), text, replaceConflicts)
    internal fun apply(store: LibraryStore, backups: File, text: String, replaceConflicts: Boolean = false): String {
        val root = prepare(text)
        require(root.optInt("schemaVersion") in 1..SCHEMA) { "迁移包 schemaVersion 不受支持" }
        val db = store.writableDatabase
        db.beginTransaction()
        val backup: String
        val changed: Int
        try {
            val before = privateSnapshot(store)
            backup = backup(before, backups)
            fun replace(table: String, rows: List<JSONObject>, values: (JSONObject) -> ContentValues) {
                rows.forEach {
                    val value = values(it); val id = value.getAsString("id")
                    val existing = if (table == "playlists") db.rawQuery("SELECT id FROM playlists WHERE id=? OR name=? COLLATE NOCASE", arrayOf(id, value.getAsString("name")))
                        else db.rawQuery("SELECT id FROM $table WHERE id=?", arrayOf(id))
                    val conflicts = existing.use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
                    if (conflicts.isEmpty() || replaceConflicts) {
                        conflicts.forEach { conflict -> db.delete(table, "id=?", arrayOf(conflict)) }
                        db.insertOrThrow(table, null, value)
                    }
                }
            }
            replace("favorites", root.optJSONArray("favorites").objects()) { row ->
                ContentValues().apply { put("id", row.getString("id")); put("payload", row.getJSONObject("payload").toString()); put("updated", row.optLong("updated", System.currentTimeMillis())) }
            }
            replace("history", root.optJSONArray("history").objects()) { row ->
                ContentValues().apply {
                    put("id", row.getString("id")); put("payload", row.getJSONObject("payload").toString())
                    put("episode", row.optString("episode")); put("position", row.optLong("position"))
                    put("duration", row.optLong("duration")); put("updated", row.optLong("updated", System.currentTimeMillis()))
                    put("line", row.optString("line"))
                }
            }
            replace("playlists", root.optJSONArray("playlists").objects()) { row ->
                ContentValues().apply { put("id", row.getString("id")); put("name", row.getString("name")); put("tracks", row.getJSONArray("tracks").toString()); put("revision", row.optLong("revision")) }
            }
            replace("sources", root.optJSONArray("sources").objects()) { row ->
                ContentValues().apply { put("id", row.getString("id")); put("payload", row.getJSONObject("payload").toString()) }
            }
            val searches = root.strings("searches")
            searches.forEach { term -> db.insertWithOnConflict("search", null, ContentValues().apply { put("term", term); put("updated", System.currentTimeMillis()) },
                if (replaceConflicts) android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE else android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE) }
            changed = MigrationUndo.record(store, before, backup)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val skipArr = root.optJSONArray("skipMemories")
        if (skipArr != null) {
            for (i in 0 until skipArr.length()) {
                val row = skipArr.optJSONObject(i) ?: continue
                val title = row.optString("title").ifBlank { row.optString("key") }
                if (title.isNotBlank()) {
                    SkipMemoryStore.save(title, row.optLong("introMs", 0L), row.optLong("outroMs", 0L), row.optBoolean("enabled", true))
                }
            }
        }
        if (changed == 0 && (skipArr == null || skipArr.length() == 0)) {
            File(backups, backup).delete()
            return "本次迁移没有资料变更，保留此前的撤销记录"
        }
        store.invalidatePersonalData()
        store.invalidateSourceData()
        val preview = preview(text)
        return "迁移合并完成（${if (replaceConflicts) "冲突采用迁入记录" else "冲突保留本机记录"}）· 包内收藏 ${preview.favorites} · 历史 ${preview.history} · 歌单 ${preview.playlists} · 来源 ${preview.sources}；可在设置→存储撤销"
    }

    internal fun privateSnapshot(store: LibraryStore): JSONObject {
        val snapshot = JSONObject().put("privateRollback", true).put("createdAt", System.currentTimeMillis())
        for (table in listOf("favorites", "history", "playlists", "sources", "search")) {
            val rows = JSONArray()
            store.readableDatabase.rawQuery("SELECT * FROM $table", null).use { cursor ->
                while (cursor.moveToNext()) {
                    val row = JSONObject()
                    cursor.columnNames.forEachIndexed { index, name -> row.put(name, when (cursor.getType(index)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                        else -> cursor.getString(index)
                    }) }
                    rows.put(row)
                }
            }
            snapshot.put(table, rows)
        }
        return snapshot
    }
    private fun backup(snapshot: JSONObject, directory: File): String {
        check(directory.isDirectory || directory.mkdirs())
        val bytes = snapshot.toString().toByteArray()
        require(directory.listFiles().orEmpty().sumOf { it.length() } + bytes.size <= 64L * 1024 * 1024) { "迁移备份已满，请先管理旧备份" }
        val target = File(directory, "migration-${java.util.UUID.randomUUID()}.json")
        val temporary = File(directory, "${java.util.UUID.randomUUID()}.tmp")
        try { temporary.writeBytes(bytes); check(temporary.renameTo(target)) } finally { temporary.delete() }
        return target.name
    }

    private fun payloads(db: android.database.sqlite.SQLiteDatabase, table: String): List<JSONObject> =
        db.rawQuery("SELECT * FROM $table", null).use { cursor ->
            buildList { while (cursor.moveToNext()) {
                val payload = JSONObject(cursor.getString(cursor.getColumnIndexOrThrow("payload")))
                add(JSONObject().put("id", payload.getString("id")).put("payload", payload)
                    .put("updated", cursor.getColumnIndex("updated").takeIf { it >= 0 }?.let(cursor::getLong) ?: 0))
            } }
        }

    private fun JSONObject.strings(name: String): List<String> {
        val array = optJSONArray(name) ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            when (val value = array.opt(index)) { is String -> value.takeIf(String::isNotBlank); else -> null }
        }
    }
}
