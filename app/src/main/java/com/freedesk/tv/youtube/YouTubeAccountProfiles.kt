package com.freedesk.tv.youtube

import org.json.JSONArray
import org.json.JSONObject

internal data class YouTubeAccountProfile(val id: String, val label: String)
internal fun checkedAccountLabel(raw: String): String = raw.trim().also {
    require(it.length in 1..24 && it.none(Char::isISOControl)) { "账号别名须为1至24个可显示字符" }
}
internal fun checkedAccountId(id: String): String = id.also { require(it == "primary" || it.matches(Regex("[a-f0-9-]{36}"))) }
internal fun youtubeAccountStorage(id: String): String = when (id) { "primary" -> "youtube"; "" -> "youtube-guest"; else -> "youtube-account-" + checkedAccountId(id) }
internal fun youtubeAccountTokenKey(id: String): String = if (checkedAccountId(id) == "primary") "tokens" else "tokens_$id"
internal fun decodeAccountProfiles(raw: String?): List<YouTubeAccountProfile> {
    if (raw == null) return listOf(YouTubeAccountProfile("primary", "默认账号"))
    val rows = JSONArray(raw); require(rows.length() <= 8)
    return (0 until rows.length()).map { index -> rows.getJSONObject(index).let { YouTubeAccountProfile(checkedAccountId(it.getString("id")), checkedAccountLabel(it.getString("label"))) } }
        .also { require(it.distinctBy { profile -> profile.id }.size == it.size) }
}
internal fun encodeAccountProfiles(profiles: List<YouTubeAccountProfile>): String = JSONArray(profiles.map { JSONObject().put("id", checkedAccountId(it.id)).put("label", checkedAccountLabel(it.label)) }).toString()
