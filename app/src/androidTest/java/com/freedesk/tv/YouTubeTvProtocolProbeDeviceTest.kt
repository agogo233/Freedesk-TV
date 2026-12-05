package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.YouTubeTvProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Test
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** Public, anonymous response shapes only. No auth store, configuration, token or signed media URL is read. */
class YouTubeTvProtocolProbeDeviceTest {
    @Test fun inspectAnonymousTvResponseShape() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeTvProtocolProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val method = YouTubeTvProvider::class.java.getDeclaredMethod("call", String::class.java, JSONObject::class.java,
            String::class.java, Continuation::class.java).apply { isAccessible = true }
        YouTubeTvProvider().use { provider ->
            val proof = JSONObject().put("anonymous", true)
            for ((endpoint, body) in listOf("browse" to JSONObject().put("browseId", "default"), "search" to JSONObject().put("query", "NASA"))) {
                val response = suspendCoroutine<JSONObject> { continuation ->
                    try {
                        val value = method.invoke(provider, endpoint, body, "", continuation)
                        if (value !== COROUTINE_SUSPENDED) continuation.resume(value as JSONObject)
                    } catch (e: Exception) { continuation.resumeWithException(e.cause ?: e) }
                }
                val counts = sortedMapOf<String, Int>(); var visited = 0
                val messages = JSONArray()
                var sample: JSONObject? = null; var nudge: JSONObject? = null
                fun safe(value: Any?, depth: Int = 0): Any? {
                    if (depth > 10) return "depth-limited"
                    return when (value) {
                        is JSONObject -> JSONObject().apply { value.keys().forEach { key ->
                            if (!Regex("token|params|tracking|logging|command|endpoint|accessibility", RegexOption.IGNORE_CASE).containsMatchIn(key)) put(key, safe(value.opt(key), depth + 1))
                        } }
                        is JSONArray -> JSONArray((0 until value.length().coerceAtMost(2)).map { safe(value.opt(it), depth + 1) })
                        is String -> if (value.startsWith("https://") || value.startsWith("//")) "[image URL omitted]" else value.take(120)
                        else -> value
                    }
                }
                fun visit(value: Any?, depth: Int) {
                    if (++visited > 100_000 || depth > 60) return
                    when (value) {
                        is JSONObject -> value.keys().forEach { key ->
                            if (key == "lockupViewModel" && sample == null) sample = safe(value.optJSONObject(key)) as? JSONObject
                            if (key == "feedNudgeRenderer" && nudge == null) nudge = safe(value.optJSONObject(key)) as? JSONObject
                            if (key.endsWith("Renderer") || key.endsWith("ViewModel") || key in setOf("error", "contents", "actions", "alerts")) counts[key] = (counts[key] ?: 0) + 1
                            if (key in setOf("error", "alertRenderer")) {
                                val record = value.optJSONObject(key)
                                val message = record?.optString("message").orEmpty().ifBlank { record?.optJSONObject("text")?.optString("simpleText").orEmpty() }
                                if (message.isNotBlank() && messages.length() < 5) messages.put(message.take(300))
                            }
                            visit(value.opt(key), depth + 1)
                        }
                        is JSONArray -> repeat(value.length()) { visit(value.opt(it), depth + 1) }
                    }
                }
                visit(response, 0)
                proof.put(endpoint, JSONObject().put("rootKeys", JSONArray(response.keys().asSequence().toList()))
                    .put("shapeCounts", JSONObject(counts)).put("messages", messages).put("nodes", visited).put("sampleLockup", sample).put("feedNudge", nudge))
            }
            File(context.filesDir, "youtube-tv-public-shape-720.json").writeText(proof.toString(2))
        }
    }
}
