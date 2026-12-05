package com.freedesk.tv

import android.content.ContentValues
import org.json.JSONArray
import org.json.JSONObject

data class MigrationUndoPreview(val token: String, val createdAt: Long, val restorable: Int,
                                val conflicts: Int, val counts: Map<String, Int>)

/** Private, transactional inverse of the last migration; never part of a portable export. */
internal object MigrationUndo {
    private val columns = linkedMapOf(
        "favorites" to listOf("id", "payload", "updated"),
        "history" to listOf("id", "payload", "episode", "position", "duration", "updated", "line"),
        "playlists" to listOf("id", "name", "tracks", "revision"),
        "sources" to listOf("id", "payload"), "search" to listOf("term", "updated"))
    private val labels = mapOf("favorites" to "收藏", "history" to "历史", "playlists" to "歌单", "sources" to "来源", "search" to "搜索词")
    private data class Change(val table: String, val key: String, val before: JSONObject?, val after: JSONObject?)
    private data class Plan(val preview: MigrationUndoPreview, val changes: List<Change>)

    fun available(store: LibraryStore): Boolean = store.readableDatabase.rawQuery("SELECT 1 FROM migration_undo WHERE id=1", null).use { it.moveToFirst() }
    private fun rows(snapshot: JSONObject, table: String): Map<String, JSONObject> {
        val array = snapshot.getJSONArray(table)
        return (0 until array.length()).associate { index -> val row = array.getJSONObject(index); row.getString(columns.getValue(table).first()) to row }
    }
    private fun same(a: JSONObject?, b: JSONObject?): Boolean {
        if (a == null || b == null) return a == b
        return a.keys().asSequence().toSet() == b.keys().asSequence().toSet() &&
            a.keys().asSequence().all { a.opt(it).toString() == b.opt(it).toString() }
    }
    /** Called within the migration transaction, so a failed import cannot publish an undo. */
    fun record(store: LibraryStore, before: JSONObject, backupName: String): Int {
        val after = Migration.privateSnapshot(store)
        val changes = JSONArray()
        for (table in columns.keys) {
            val old = rows(before, table); val current = rows(after, table)
            for (key in old.keys + current.keys) if (!same(old[key], current[key])) changes.put(JSONObject()
                .put("table", table).put("key", key).put("before", old[key] ?: JSONObject.NULL).put("after", current[key] ?: JSONObject.NULL))
        }
        if (changes.length() == 0) return 0
        require(changes.length() <= 100000) { "迁移撤销记录数量超限，未修改本机资料" }
        val document = JSONObject().put("version", 1).put("token", java.util.UUID.randomUUID().toString())
            .put("createdAt", System.currentTimeMillis()).put("backup", backupName).put("changes", changes).toString()
        require(document.toByteArray().size <= 16 * 1024 * 1024) { "迁移撤销记录超过16 MiB，未修改本机资料" }
        store.writableDatabase.insertWithOnConflict("migration_undo", null, ContentValues().apply { put("id", 1); put("payload", document) },
            android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) }
        return changes.length()
    }
    private fun plan(store: LibraryStore): Plan? {
        val text = store.readableDatabase.rawQuery("SELECT payload FROM migration_undo WHERE id=1", null)
            .use { if (it.moveToFirst()) it.getString(0) else null } ?: return null
        require(text.toByteArray().size <= 16 * 1024 * 1024) { "迁移撤销记录超限" }
        val root = JSONObject(text)
        require(root.getInt("version") == 1) { "迁移撤销记录版本不支持" }
        val array = root.getJSONArray("changes")
        require(array.length() in 1..100000) { "迁移撤销记录数量无效" }
        val changes = (0 until array.length()).map { index ->
            val row = array.getJSONObject(index); val table = row.getString("table"); val key = row.getString("key")
            require(table in columns && key.isNotBlank()) { "迁移撤销记录身份无效" }
            fun value(name: String): JSONObject? {
                require(row.has(name) && (row.isNull(name) || row.opt(name) is JSONObject)) { "迁移撤销记录内容无效" }
                return row.optJSONObject(name)?.also { value ->
                require(value.keys().asSequence().toSet() == columns.getValue(table).toSet() &&
                    value.getString(columns.getValue(table).first()) == key) { "迁移撤销记录字段无效" }
                }
            }
            Change(table, key, value("before"), value("after")).also { require(it.before != null || it.after != null) }
        }
        require(changes.map { it.table to it.key }.toSet().size == changes.size) { "迁移撤销记录重复" }
        val current = Migration.privateSnapshot(store)
        val currentRows = columns.keys.associateWith { rows(current, it) }
        val accepted = changes.filter { same(it.after, currentRows.getValue(it.table)[it.key]) }.toMutableList()
        val acceptedKeys = accepted.map { it.table to it.key }.toSet()
        // Playlist name uniqueness ties replacement/deletion rows together. Never restore half a group.
        val playlists = changes.filter { it.table == "playlists" }
        val playlistKeys = playlists.map { it.key }.toSet()
        val playlistConflict = playlists.any { (it.table to it.key) !in acceptedKeys } || playlists.any { change ->
            change.before?.let { before -> store.readableDatabase.rawQuery("SELECT id FROM playlists WHERE name=? COLLATE NOCASE", arrayOf(before.getString("name")))
                .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }.any { it != change.key && it !in playlistKeys } } } ?: false
        }
        if (playlistConflict) accepted.removeAll { it.table == "playlists" }
        val preview = MigrationUndoPreview(root.getString("token"), root.getLong("createdAt"), accepted.size, changes.size - accepted.size,
            accepted.groupingBy { labels.getValue(it.table) }.eachCount())
        return Plan(preview, accepted)
    }
    fun preview(store: LibraryStore): MigrationUndoPreview? {
        val db = store.readableDatabase
        db.beginTransactionNonExclusive()
        try { return plan(store)?.preview }
        catch (_: org.json.JSONException) { throw IllegalArgumentException("迁移撤销记录损坏，未修改本机资料") }
        finally { db.endTransaction() }
    }
    fun restore(store: LibraryStore, token: String, keepConflicts: Boolean = false): String {
        val db = store.writableDatabase
        db.beginTransaction()
        val result = try {
            val plan = plan(store) ?: error("没有可撤销的迁移")
            require(plan.preview.token == token) { "迁移记录已变化，请重新预览" }
            require(plan.preview.conflicts == 0 || keepConflicts) { "资料在迁移后发生修改，请重新预览冲突" }
            require(plan.changes.isNotEmpty()) { "所有记录均有后续修改，没有可自动撤销的内容" }
            for (change in plan.changes) db.delete(change.table, "${columns.getValue(change.table).first()}=?", arrayOf(change.key))
            for (change in plan.changes) change.before?.let { before ->
                val values = ContentValues()
                for (column in columns.getValue(change.table)) {
                    if (before.isNull(column)) values.putNull(column) else if (column in setOf("updated", "position", "duration", "revision")) values.put(column, before.getLong(column))
                    else values.put(column, before.getString(column))
                }
                if (change.table == "sources") {
                    val source = Source.from(JSONObject(values.getAsString("payload")))
                    values.put("payload", source.copy(enabled = source.enabled && source.kind != 3,
                        runtimeSha256 = "", runtimeConfigDigest = "", runtimeApprovedAt = 0, webParseApproved = false).json().toString())
                }
                db.insertOrThrow(change.table, null, values)
            }
            db.delete("migration_undo", "id=1", null)
            db.setTransactionSuccessful()
            "已撤销迁移 ${plan.preview.restorable} 条记录${if (plan.preview.conflicts > 0) "；保留 ${plan.preview.conflicts} 条后续修改" else ""}；动态来源需重新预检与批准"
        } catch (_: org.json.JSONException) { throw IllegalArgumentException("迁移撤销记录损坏，未修改本机资料") }
        finally { db.endTransaction() }
        store.invalidatePersonalData()
        store.invalidateSourceData()
        return result
    }
}
