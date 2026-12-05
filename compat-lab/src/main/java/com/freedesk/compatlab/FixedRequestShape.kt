package com.freedesk.compatlab

import okhttp3.Request
import org.json.JSONObject
import java.util.Base64
import java.util.Random

/** Observes the already generated fixed-source request; never changes or sends an authentication value. */
internal object FixedRequestShape {
    fun observe(request: Request): JSONObject {
        val url = request.url
        val result = JSONObject().put("keywordMatches", url.queryParameter("wd") == "斯图尔特未能拯救世界")
            .put("authFieldsPresent", listOf("sign", "ssid", "token").count { url.queryParameterValues(it).size == 1 })
            .put("headerProfileMatches", request.header("User-Agent") == "Mozilla/5.0 (Windows NT 10.0; Win64; x64)" && request.header("Connection").equals("Keep-Alive", true))
        val decoded = runCatching { Base64.getDecoder().decode(url.queryParameter("ssid").orEmpty().replace('.', '=').filterNot(Char::isWhitespace)).toString(Charsets.US_ASCII) }.getOrNull()
        val clock = decoded?.takeIf { it.matches(Regex("[0-9]{31}")) }?.filterIndexed { index, _ -> index < 26 && index % 2 == 1 }?.toLongOrNull()
        result.put("embeddedClockPresent", clock != null)
        if (clock != null) {
            result.put("embeddedClockMs", clock).put("requestGenerationAgeMs", System.currentTimeMillis() - clock)
            val seed = 2 * (clock / 1000)
            fun match(name: String, count: Int, delta: Int, alphabet: String): Int? = (-2..2).firstOrNull { offset ->
                val random = Random(seed + delta + offset)
                val candidate = buildString { repeat(count) { append(alphabet[random.nextInt(alphabet.length)]) } }
                candidate == url.queryParameter(name)
            }
            val first = match("sign", 60, 60, "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ")
            val second = match("token", 38, 38, "XYZ0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVW")
            result.put("firstTimePatternMatches", first != null).put("secondTimePatternMatches", second != null)
                .put("firstSeedOffset", first ?: JSONObject.NULL).put("secondSeedOffset", second ?: JSONObject.NULL)
                .put("seedOffsetsAgree", first != null && first == second)
        }
        return result
    }
}
