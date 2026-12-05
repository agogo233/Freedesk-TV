package com.freedesk.tv

import android.content.ContentValues
import android.database.sqlite.SQLiteConstraintException
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class PlaylistTrack(val id: String, val media: Media)
data class MusicPlaylist(val id: String, val name: String, val tracks: List<PlaylistTrack>, val revision: Long)

fun LibraryStore.playlists(): List<MusicPlaylist> = readableDatabase.rawQuery("SELECT id,name,tracks,revision FROM playlists ORDER BY rowid", null).use { cursor ->
    buildList {
        while (cursor.moveToNext()) {
            val tracks = JSONArray(cursor.getString(2)).objects().map { PlaylistTrack(it.getString("id"), Media.from(it.getJSONObject("media"))) }
            add(MusicPlaylist(cursor.getString(0), cursor.getString(1), tracks, cursor.getLong(3)))
        }
    }
}

private fun playlistName(value: String): String = value.trim().also {
    require(it.isNotEmpty() && it.length <= 80 && it.none { c -> c.isISOControl() }) { "歌单名称需为 1–80 个字符，不能包含控制字符" }
}

fun LibraryStore.createPlaylist(name: String): String {
    val id = UUID.randomUUID().toString()
    try {
        writableDatabase.insertOrThrow("playlists", null, ContentValues().apply {
            put("id", id); put("name", playlistName(name)); put("tracks", "[]"); put("revision", 0)
        })
    } catch (_: SQLiteConstraintException) { error("已存在同名歌单，请使用其他名称") }
    return id
}

// The whole snapshot and revision change in one SQL statement; stale screens cannot overwrite edits.
fun LibraryStore.updatePlaylist(previous: MusicPlaylist, name: String = previous.name, tracks: List<PlaylistTrack> = previous.tracks) {
    require(tracks.size <= 5000) { "每份歌单最多 5000 项" }
    require(tracks.map { it.id }.distinct().size == tracks.size && tracks.all { it.id.isNotBlank() && it.media.domain == "music" && it.media.lines.firstOrNull()?.episodes?.firstOrNull() != null }) { "歌单曲目无效" }
    val json = JSONArray(tracks.map { JSONObject().put("id", it.id).put("media", it.media.json()) }).toString()
    require(json.toByteArray().size <= 4 * 1024 * 1024) { "歌单数据超过 4 MB，请拆分歌单" }
    try {
        val count = writableDatabase.update("playlists", ContentValues().apply {
            put("name", playlistName(name)); put("tracks", json); put("revision", previous.revision + 1)
        }, "id=? AND revision=?", arrayOf(previous.id, previous.revision.toString()))
        check(count == 1) { "歌单已发生变化，请重新打开后再编辑" }
    } catch (_: SQLiteConstraintException) { error("已存在同名歌单，请使用其他名称") }
}

fun LibraryStore.deletePlaylist(previous: MusicPlaylist) {
    check(writableDatabase.delete("playlists", "id=? AND revision=?", arrayOf(previous.id, previous.revision.toString())) == 1) { "歌单已发生变化，请重新打开后再删除" }
}

fun playlistTracks(songs: List<Media>): List<PlaylistTrack> = songs.map { PlaylistTrack(UUID.randomUUID().toString(), it) }
