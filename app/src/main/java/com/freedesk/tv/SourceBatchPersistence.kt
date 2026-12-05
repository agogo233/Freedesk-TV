package com.freedesk.tv

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

internal fun createSourceBatchTables(db: SQLiteDatabase) {
    db.execSQL("CREATE TABLE IF NOT EXISTS source_batch_results(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
    db.execSQL("CREATE TABLE IF NOT EXISTS source_batch_undo(id TEXT PRIMARY KEY,payload TEXT NOT NULL)")
    db.execSQL("CREATE TABLE IF NOT EXISTS source_batch_summary(id INTEGER PRIMARY KEY,payload TEXT NOT NULL)")
}
private fun SQLiteDatabase.putBatch(table: String, id: String, payload: JSONObject) {
    insertWithOnConflict(table, null, ContentValues().apply { put("id", id); put("payload", payload.toString()) }, SQLiteDatabase.CONFLICT_REPLACE)
}
internal fun LibraryStore.startSourceBatch(total: Int) {
    val db = writableDatabase; db.beginTransactionNonExclusive()
    try {
        db.delete("source_batch_results", null, null)
        db.putBatch("source_batch_summary", "1", JSONObject().put("total", total).put("completed", 0).put("running", true).put("cancelled", false))
        db.setTransactionSuccessful()
    } finally { db.endTransaction() }
    if (!db.inTransaction()) invalidateSourceData()
}
internal fun LibraryStore.recordSourceBatch(result: SourceCheckResult) {
    val db = writableDatabase; db.beginTransactionNonExclusive()
    try {
        val current = source(result.source.id)
        if (current != null && result.appliesTo(current)) db.putBatch("source_batch_results", current.id, SourceCheckSnapshot.of(result).json())
        val summary = db.rawQuery("SELECT payload FROM source_batch_summary WHERE id=1", null).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null }
        if (summary != null) db.putBatch("source_batch_summary", "1", summary.put("completed", summary.optInt("completed") + 1))
        db.setTransactionSuccessful()
    } finally { db.endTransaction() }
    if (!db.inTransaction()) invalidateSourceData()
}
internal fun LibraryStore.finishSourceBatch(cancelled: Boolean) {
    val db = writableDatabase
    val summary = db.rawQuery("SELECT payload FROM source_batch_summary WHERE id=1", null).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null } ?: return
    db.putBatch("source_batch_summary", "1", summary.put("running", false).put("cancelled", cancelled))
    if (!db.inTransaction()) invalidateSourceData()
}
internal fun LibraryStore.sourceBatchProgress(sourcesById: Map<String, Source>? = null): SourceBatchProgress? {
    val db = readableDatabase
    val summary = db.rawQuery("SELECT payload FROM source_batch_summary WHERE id=1", null).use { if (it.moveToFirst()) JSONObject(it.getString(0)) else null } ?: return null
    val current = sourcesById ?: sources().associateBy { it.id }
    val results = db.rawQuery("SELECT payload FROM source_batch_results", null).use { cursor -> buildMap {
        while (cursor.moveToNext()) runCatching {
            val saved = SourceCheckSnapshot.from(JSONObject(cursor.getString(0)))
            current[saved.id]?.takeIf(saved::appliesTo)?.let { put(it.id, SourceCheckResult(it, saved.state, saved.checkedAt)) }
        }
    } }
    // A persisted running flag means the old process stopped. Never silently restart remote code.
    return SourceBatchProgress(summary.optInt("total"), summary.optInt("completed"), running = false, results = results,
        cancelled = summary.optBoolean("cancelled") || summary.optBoolean("running"))
}
internal fun LibraryStore.recordBatchUndo(db: SQLiteDatabase, source: Source) =
    db.putBatch("source_batch_undo", source.id, SourceCheckSnapshot.of(SourceCheckResult(source, SourceCheckState.UNSUPPORTED)).json())
internal fun LibraryStore.sourceBatchUndo(sourcesById: Map<String, Source> = sources().associateBy { it.id }): List<Source> {
    return readableDatabase.rawQuery("SELECT payload FROM source_batch_undo", null).use { cursor -> buildList {
        while (cursor.moveToNext()) runCatching {
            val saved = SourceCheckSnapshot.from(JSONObject(cursor.getString(0)))
            sourcesById[saved.id]?.takeIf { !it.enabled && saved.appliesTo(it) }?.let(::add)
        }
    } }
}
internal fun LibraryStore.clearBatchUndo() {
    val db = writableDatabase
    if (db.delete("source_batch_undo", null, null) > 0 && !db.inTransaction()) invalidateSourceData()
}
