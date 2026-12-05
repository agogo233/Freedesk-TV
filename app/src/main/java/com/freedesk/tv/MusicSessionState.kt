package com.freedesk.tv

import org.json.JSONArray
import org.json.JSONObject

data class QueuedSong(val id: String, val media: Media, val episode: Episode, val line: String, val removeAfterPlay: Boolean = false)

data class MusicSessionState(val queue: List<QueuedSong>, val currentId: String, val position: Long,
                             val repeatMode: Int, val shuffle: Boolean, val navigation: MusicNavigation = MusicNavigation()) {
    fun queueJson(): String = JSONArray(queue.map {
        JSONObject().put("id", it.id).put("media", it.media.json()).put("name", it.episode.name)
            .put("url", it.episode.url).put("line", it.line).put("removeAfterPlay", it.removeAfterPlay)
    }).toString()

    companion object {
        fun from(json: String, currentId: String, position: Long, repeatMode: Int, shuffle: Boolean, navigation: String = "{}"): MusicSessionState {
            val rows = JSONArray(json)
            val queue = (0 until rows.length()).map { index -> rows.getJSONObject(index).let {
                QueuedSong(it.getString("id"), Media.from(it.getJSONObject("media")), Episode(it.getString("name"), it.getString("url")), it.getString("line"), it.optBoolean("removeAfterPlay"))
            } }
            require(queue.map { it.id }.distinct().size == queue.size) { "队列项标识重复" }
            require(queue.all { it.media.domain == "music" }) { "音乐队列含非音乐项" }
            return MusicSessionState(queue, currentId, position.coerceAtLeast(0), repeatMode.coerceIn(0, 2), shuffle, MusicNavigation.from(navigation))
        }
    }
}

data class MusicNavigation(val order: List<String> = emptyList(), val history: List<String> = emptyList(), val cursor: Int = -1, val next: String = "") {
    fun json(): String = JSONObject().put("order", JSONArray(order)).put("history", JSONArray(history)).put("cursor", cursor).put("next", next).toString()
    fun retain(ids: Set<String>): MusicNavigation {
        val retained = history.filter { it in ids }
        val index = history.take(cursor + 1).count { it in ids } - 1
        return copy(order = order.filter { it in ids }.distinct(), history = retained, cursor = index.coerceIn(-1, retained.lastIndex), next = next.takeIf { it in ids }.orEmpty())
    }
    fun visit(id: String): MusicNavigation = if (id.isBlank() || history.getOrNull(cursor) == id) this
        else copy(history = history.take(cursor + 1) + id, cursor = cursor + 1)
    companion object {
        fun from(json: String): MusicNavigation {
            val value = JSONObject(json)
            fun strings(key: String): List<String> = value.optJSONArray(key)?.let { rows -> (0 until rows.length()).map { rows.getString(it) } }.orEmpty()
            val history = strings("history")
            return MusicNavigation(strings("order").distinct(), history, value.optInt("cursor", -1).coerceIn(-1, history.lastIndex), value.optString("next"))
        }
    }
}
