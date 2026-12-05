package com.freedesk.tv

import org.json.JSONObject

/** Convert the legacy host parse token into the existing opt-in web task, never a raw proxy. */
internal fun spiderApiWebTask(text: String): String {
    val result = JSONObject(text)
    val rawWasString = result.opt("url") is String
    val url = normalizePlaybackUrlField(result)
    if (!url.startsWith("proxy://")) return if (rawWasString) text else result.toString()
    val query = url.removePrefix("proxy://").removePrefix("?")
    require(query.length <= 32 * 1024)
    val fields = query.split('&').map { part -> part.substringBefore('=') to java.net.URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }
    if (fields.firstOrNull { it.first == "go" }?.second != "SuperParse") return if (rawWasString) text else result.toString()
    require(fields.map { it.first }.distinct().size == fields.size && fields.size <= 8) { "网页任务参数冲突" }
    require(result.optString("playUrl").isBlank()) { "网页任务不支持地址前缀" }
    val encoded = fields.firstOrNull { it.first == "url" }?.second ?: error("网页任务没有地址")
    val target = String(java.util.Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
    return result.put("url", CatalogParser.httpUrl(target)).put("parse", 1).put("jx", 0).toString()
}
