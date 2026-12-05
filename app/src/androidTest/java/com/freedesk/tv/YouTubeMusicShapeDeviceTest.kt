package com.freedesk.tv

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Anonymous response-shape observation. No JSON samples, IDs, titles, cursors or URLs are saved. */
class YouTubeMusicShapeDeviceTest {
    @Test fun observeAnonymousMusicSearchShapesAndContinuationTermination() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeMusicShapeProbe") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.filesDir, "youtube-music-shape-742.json")
        val started = SystemClock.elapsedRealtime()
        val queries = JSONObject()
        val proof = JSONObject().put("status", "running").put("anonymous", true).put("rawDataExported", false)
            .put("queries", queries).put("callCount", 0)
        fun save() { proof.put("elapsedMs", SystemClock.elapsedRealtime() - started); file.writeText(proof.toString(2)) }
        val method = YouTubeTvProvider::class.java.getDeclaredMethod("call", String::class.java,
            JSONObject::class.java, String::class.java, Continuation::class.java).apply { isAccessible = true }
        val filter = YouTubeSearchFilter(order = "relevance")
        save()
        try {
            YouTubeTvProvider().use { provider ->
                suspend fun request(endpoint: String, body: JSONObject): JSONObject = suspendCancellableCoroutine { continuation ->
                    try {
                        val result = method.invoke(provider, endpoint, body, "", continuation)
                        if (result !== COROUTINE_SUSPENDED && continuation.isActive) continuation.resume(result as JSONObject)
                    } catch (failure: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(failure.cause ?: failure)
                    }
                }
                val completed = withTimeoutOrNull(120_000) {
                    val browse = JSONObject().put("status", "running")
                    proof.put("musicBrowse", browse).put("callCount", 1); save()
                    val browseStart = SystemClock.elapsedRealtime()
                    try {
                        val response = request("browse", JSONObject().put("browseId", "FEtopics_music"))
                        browse.put("shape", shape(response))
                        val page = try { parseTvCatalog(response) }
                        catch (failure: Exception) { browse.put("parseFailed", true); throw failure }
                        browse.put("itemsCount", page.items.size).put("nextLength", page.next.length).put("status", "observed")
                    } catch (cancelled: CancellationException) {
                        browse.put("status", "deadline"); throw cancelled
                    } catch (_: Exception) { browse.put("status", "request_error") }
                    finally { browse.put("elapsedMs", SystemClock.elapsedRealtime() - browseStart); save() }
                    for ((name, query) in listOf("musicZh" to "音乐", "musicEn" to "music",
                        "chineseMusic" to "华语音乐", "musicVideos" to "music videos")) {
                        val pages = JSONArray()
                        val summary = JSONObject().put("status", "running").put("pages", pages).put("callCount", 0)
                        queries.put(name, summary)
                        val begin = SystemClock.elapsedRealtime()
                        val ids = mutableSetOf<String>(); val visited = mutableSetOf<String>()
                        var cursor = ""; var stopReason = "fetch_limit"
                        try {
                            for (index in 0 until 12) {
                                if (!visited.add(cursor)) { stopReason = "repeated_cursor"; break }
                                val row = JSONObject().put("page", index + 1).put("status", "running")
                                    .put("requestCursorLength", cursor.length)
                                pages.put(row)
                                val pageStart = SystemClock.elapsedRealtime()
                                val calls = summary.getInt("callCount") + 1
                                check(calls <= 12 && proof.getInt("callCount") < 49)
                                summary.put("callCount", calls); proof.put("callCount", proof.getInt("callCount") + 1); save()
                                try {
                                    val response = request("search", youtubeTvSearchBody(query, filter, cursor))
                                    row.put("shape", shape(response))
                                    val page = try { parseTvSearchCatalog(response, "video") }
                                    catch (failure: Exception) {
                                        row.put("parseFailed", true); throw failure
                                    }
                                    val valid = page.items.filter { it.kind == "video" && youtubeVideoId(it.id) == it.id }
                                    val newIds = valid.count { ids.add(it.id) }
                                    val same = page.next.isNotBlank() && page.next == cursor
                                    val cycle = page.next.isNotBlank() && page.next in visited
                                    row.put("parsedCount", page.items.size).put("validCount", valid.size).put("newIds", newIds)
                                        .put("totalDistinct", ids.size).put("cursorLength", page.next.length)
                                        .put("previousCursorSame", same).put("cycle", cycle)
                                        .put("noticePresent", page.notice.isNotBlank())
                                        .put("mismatchNotice", page.notice.startsWith("TV_MAIN_KIND_MISMATCH:"))
                                        .put("mismatchCount", if (page.notice.startsWith("TV_MAIN_KIND_MISMATCH:"))
                                            page.notice.substringAfter(':').toIntOrNull() ?: 0 else 0)
                                        .put("status", "observed")
                                    summary.put("totalDistinct", ids.size)
                                    if (ids.size >= 100) { stopReason = "target"; break }
                                    if (page.next.isBlank()) { stopReason = "no_cursor"; break }
                                    if (cycle) { stopReason = "repeated_cursor"; break }
                                    cursor = page.next
                                } catch (cancelled: CancellationException) {
                                    row.put("status", "cancelled"); stopReason = "deadline"; throw cancelled
                                } catch (_: Exception) {
                                    row.put("status", "request_error"); stopReason = "request_error"; break
                                } finally { row.put("elapsedMs", SystemClock.elapsedRealtime() - pageStart); save() }
                            }
                        } finally {
                            summary.put("status", if (stopReason == "deadline") "deadline" else "observed")
                                .put("stopReason", stopReason).put("totalDistinct", ids.size)
                                .put("elapsedMs", SystemClock.elapsedRealtime() - begin); save()
                        }
                    }
                    true
                }
                proof.put("deadlineExceeded", completed != true)
            }
            proof.put("status", "observed")
        } catch (failure: Throwable) {
            proof.put("status", "failed"); throw failure
        } finally { save() }
    }

    private fun shape(response: JSONObject): JSONObject {
        val renderers = sortedMapOf<String, Int>(); val types = sortedMapOf<String, Int>()
        val roots = JSONObject()
        for (key in listOf("contents", "continuationContents", "onResponseReceivedActions", "onResponseReceivedCommands",
            "responseContext", "error", "topbar", "frameworkUpdates")) roots.put(key, if (response.has(key)) 1 else 0)
        val rawTokens = mutableSetOf<String>()
        var candidates = 0; var commands = 0; var buttonCommands = 0; var visited = 0; var limited = false
        var tilesWithSelectContinuations = 0; var tileSelectTokens = 0
        val schemaKey = Regex("[A-Za-z][A-Za-z0-9]{0,100}")
        val contentType = Regex("(?:TILE|LOCKUP)_CONTENT_TYPE_[A-Z_]{1,60}")
        fun candidate(value: Any?, command: Boolean, inButtonCommand: Boolean) {
            val token = value as? String ?: return
            if (token.isBlank()) return
            candidates++; rawTokens.add(token)
            if (command) commands++
            if (inButtonCommand) buttonCommands++
        }
        fun visit(value: Any?, depth: Int, inButton: Boolean = false, inButtonCommand: Boolean = false) {
            if (depth > 60 || visited >= 100_000) { limited = true; return }
            visited++
            when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext() && visited < 100_000) {
                        val key = keys.next(); val child = value.opt(key)
                        if (schemaKey.matches(key) && (key.endsWith("Renderer") || key.endsWith("ViewModel")))
                            renderers[key] = (renderers[key] ?: 0) + 1
                        if (key == "tileRenderer") {
                            val selected = (child as? JSONObject)?.optJSONObject("onSelectCommand")
                            if (selected?.has("continuations") == true) tilesWithSelectContinuations++
                            val continuations = selected?.optJSONArray("continuations")
                            if (continuations != null) {
                                if (continuations.length() > 100_000) limited = true
                                for (index in 0 until continuations.length().coerceAtMost(100_000)) {
                                    val entry = continuations.optJSONObject(index) ?: continue
                                    for ((wrapper, field) in listOf("nextContinuationData" to "continuation",
                                        "reloadContinuationData" to "continuation", "continuationCommand" to "token")) {
                                        if ((entry.optJSONObject(wrapper)?.opt(field) as? String)?.isNotBlank() == true) tileSelectTokens++
                                    }
                                }
                            }
                        }
                        if (key == "contentType") {
                            val type = (child as? String)?.takeIf(contentType::matches) ?: "other"
                            types[type] = (types[type] ?: 0) + 1
                        }
                        if (key == "continuationCommand") candidate((child as? JSONObject)?.opt("token"), true, inButtonCommand)
                        if (key in setOf("nextContinuationData", "reloadContinuationData", "timedContinuationData", "invalidationContinuationData"))
                            candidate((child as? JSONObject)?.opt("continuation"), false, inButtonCommand)
                        visit(child, depth + 1, inButton || key in setOf("buttonRenderer", "buttonViewModel"),
                            inButtonCommand || inButton && key == "command")
                    }
                    if (keys.hasNext()) limited = true
                }
                is JSONArray -> {
                    var index = 0
                    while (index < value.length() && visited < 100_000) visit(value.opt(index++), depth + 1, inButton, inButtonCommand)
                    if (index < value.length()) limited = true
                }
            }
        }
        visit(response, 0)
        return JSONObject().put("rootCounts", roots).put("rendererViewModelCounts", JSONObject(renderers))
            .put("contentTypeCounts", JSONObject(types)).put("nodes", visited).put("shapeLimitReached", limited)
            .put("contentsAndContinuationContents", response.has("contents") && response.has("continuationContents"))
            .put("contentsAndActions", response.has("contents") && (response.has("onResponseReceivedActions") || response.has("onResponseReceivedCommands")))
            .put("continuationContentsAndActions", response.has("continuationContents") && (response.has("onResponseReceivedActions") || response.has("onResponseReceivedCommands")))
            .put("rawContinuationCandidates", candidates).put("rawDistinctContinuations", rawTokens.size)
            .put("continuationCommandCandidates", commands).put("buttonCommandContinuationCandidates", buttonCommands)
            .put("tilesWithSelectContinuations", tilesWithSelectContinuations).put("tileSelectContinuationCandidates", tileSelectTokens)
    }
}
