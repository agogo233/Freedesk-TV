package com.github.catvod.crawler

import com.google.gson.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

internal object CatVodRequests {
    /** Preserve request order and JSON values; bound concurrency, response size and total time. */
    fun execute(array: JsonArray): String = runBlocking {
        require(array.size() <= 16) { "批量请求数量超限" }
        val limit = Semaphore(6)
        withTimeout(25_000) {
            val values = array.filter { it.isJsonObject }.map { item -> async {
                limit.withPermit {
                    try {
                        val obj = item.asJsonObject
                        fun text(key: String) = obj.get(key)?.takeUnless { it.isJsonNull }?.asString.orEmpty()
                        val method = text("method").ifBlank { "GET" }.uppercase()
                        require(method in setOf("GET", "POST"))
                        val headers = obj.get("headers")?.takeUnless { it.isJsonNull }?.let {
                            val record = JSONObject(it.toString())
                            require(record.length() <= 32) { "请求头数量超限" }
                            record.keys().asSequence().associateWith { key ->
                                val value = record.optString(key)
                                require(key.isNotBlank() && key.length <= 128 && value.length <= 8192 && !value.contains('\r') && !value.contains('\n')) { "请求头无效" }
                                value
                            }
                        }.orEmpty()
                        val data = obj.get("data")?.takeUnless { it.isJsonNull }
                        val form = if (method == "POST" && text("postType").equals("form", true) && data?.isJsonObject == true)
                            data.asJsonObject.entrySet().associate { it.key to it.value.asString } else null
                        val body = if (method == "POST" && form == null) data?.let { if (it.isJsonPrimitive) it.asString else it.toString() }.orEmpty() else null
                        require(body == null || body.length <= 256 * 1024)
                        val response = CatVodHttp.fetch(text("url"), headers, form, body)
                        val trimmed = response.trimStart()
                        if (trimmed.startsWith('{') || trimmed.startsWith('[')) runCatching { JsonParser.parseString(response) }.getOrElse { JsonPrimitive(response) }
                        else JsonPrimitive(response)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { JsonPrimitive("") }
                }
            } }.awaitAll()
            JsonArray().apply { values.forEach(::add) }.toString().also { require(it.toByteArray(Charsets.UTF_8).size <= 256 * 1024) { "批量响应总大小超限" } }
        }
    }
}
