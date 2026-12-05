package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class YouTubeDramaDeviceTest {
    @Test fun publicDramaVideoAndPlaylistBatches() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeDramaProbe") == "true")
        val proof = JSONObject().put("status", "running").put("credentialsRead", false)
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "youtube-drama-745.json")
        try { YouTubeTvProvider().use { provider ->
            for (playlists in listOf(false, true)) {
                val batcher = YouTubeCatalogBatcher()
                val kind = if (playlists) "playlist" else "video"
                val query = youtubeDramaQuery("全部", "不限", playlists)
                val filter = YouTubeSearchFilter(type = kind, order = "relevance")
                val first = batcher.load("drama-$kind", kind = kind) { provider.search(query, filter, it, "") }
                proof.put("${kind}FirstCount", first.items.size)
                assertTrue(first.items.isNotEmpty()); assertTrue(first.items.size <= 100)
                assertTrue(first.items.all { it.kind == kind })
                assertEquals(first.items.size, first.items.map { it.id }.distinct().size)
                if (first.next.isNotBlank()) {
                    val second = batcher.load("drama-$kind", first.next, first.items.map { it.id }.toSet(), kind) { provider.search(query, filter, it, "") }
                    proof.put("${kind}NextCount", second.items.size)
                    assertTrue(second.items.isNotEmpty()); assertTrue(second.items.size <= 100)
                    assertTrue(second.items.none { row -> first.items.any { it.id == row.id } })
                }
            }
            proof.put("status", "passed")
        } } catch (failure: Throwable) { proof.put("status", "failed").put("failureType", failure.javaClass.simpleName); throw failure }
        finally { file.writeText(proof.toString(2)) }
    }
    @Test fun formalDramaEntryAndFiltersAreReachable() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeDramaProbe") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val proof = JSONObject().put("status", "running").put("credentialsExported", false)
        fun nodes(): List<android.view.accessibility.AccessibilityNodeInfo> = buildList {
            fun visit(node: android.view.accessibility.AccessibilityNodeInfo?) {
                if (node == null || size > 1500 || !node.refresh()) return
                add(node); repeat(node.childCount) { visit(node.getChild(it)) }
            }
            visit(inst.uiAutomation.rootInActiveWindow)
        }
        suspend fun click(label: String) {
            kotlinx.coroutines.withTimeout(20_000) {
                while (true) {
                    var node = nodes().firstOrNull { it.isVisibleToUser && it.text?.toString() == label }
                    while (node != null && !node.isClickable) node = node.parent
                    if (node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) break
                    kotlinx.coroutines.delay(100)
                }
            }
        }
        suspend fun loaded(playlists: Boolean = false) {
            kotlinx.coroutines.withTimeout(70_000) {
                while (nodes().none { it.isVisibleToUser && it.text?.toString() == if (playlists) "100个播放列表" else "100个视频" }) kotlinx.coroutines.delay(200)
            }
        }
        try {
            context.startActivity(android.content.Intent(context, YouTubeClientActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            click("短剧")
            kotlinx.coroutines.withTimeout(20_000) { while (nodes().none { it.text?.toString() in listOf("形式：全集视频", "形式：分集播放列表") }) kotlinx.coroutines.delay(100) }
            if (nodes().any { it.text?.toString() == "形式：分集播放列表" }) click("形式：分集播放列表")
            loaded()
            proof.put("entryCount", 100)
            click("都市"); loaded(); proof.put("topicFilterReachable", true)
            click("形式：全集视频"); loaded(true); proof.put("playlistFilterCount", 100)
            kotlinx.coroutines.delay(2500)
            inst.uiAutomation.takeScreenshot()?.let { bitmap ->
                File(context.filesDir, "youtube-drama-ui-745.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
            }
            proof.put("status", "passed")
        } catch (failure: Throwable) { proof.put("status", "failed").put("failureType", failure.javaClass.simpleName); throw failure }
        finally { File(context.filesDir, "youtube-drama-ui-745.json").writeText(proof.toString(2)) }
    }
    @Test fun publicThumbnailShapeProbe() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeThumbnailProbe") == "true")
        val proof = JSONObject()
        YouTubeTvProvider().use { provider ->
            for (kind in listOf("video", "playlist")) {
                val method = YouTubeTvProvider::class.java.getDeclaredMethod("call", String::class.java, JSONObject::class.java, String::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
                val json = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<JSONObject> { continuation ->
                    method.invoke(provider, "search", youtubeTvSearchBody(youtubeDramaQuery("全部", "不限", kind == "playlist"), YouTubeSearchFilter(type = kind, order = "relevance"), ""), "", continuation)
                }
                val paths = linkedSetOf<String>()
                val urlShapes = org.json.JSONArray()
                fun visit(value: Any?, path: String, depth: Int) {
                    if (depth > 35) return
                    when(value) {
                        is JSONObject -> value.keys().forEach { key ->
                            if (key == "url" && (path.contains("thumbnail", true) || path.contains("image", true))) { paths.add(path + ".url"); if (urlShapes.length() < 3) { val url = value.optString(key); val uri = runCatching { java.net.URI(url) }.getOrNull(); urlShapes.put(JSONObject().put("length", url.length).put("scheme", uri?.scheme).put("host", uri?.host).put("port", uri?.port)) } }
                            else visit(value.opt(key), path + "." + key, depth + 1)
                        }
                        is org.json.JSONArray -> repeat(value.length().coerceAtMost(30)) { visit(value.opt(it), path + "[]", depth + 1) }
                    }
                }
                visit(json, "root", 0)
                proof.put(kind, org.json.JSONArray(paths.toList()))
                proof.put(kind + "Shapes", urlShapes)
                val parsed = parseTvSearchCatalog(json, kind)
                proof.put(kind + "ParsedImages", parsed.items.count { it.thumbnail.isNotBlank() }); assertTrue("Missing thumbnail URLs for " + kind, parsed.items.all { it.thumbnail.isNotBlank() })
                val image = parsed.items.firstOrNull { it.thumbnail.isNotBlank() }
                if (image != null) { val loader = coil.ImageLoader(InstrumentationRegistry.getInstrumentation().targetContext); try { val result = loader.execute(coil.request.ImageRequest.Builder(InstrumentationRegistry.getInstrumentation().targetContext).data(image.thumbnail).build()); proof.put(kind + "ImageResult", result.javaClass.simpleName); assertTrue("Image failed to decode for " + kind, result is coil.request.SuccessResult); if (result is coil.request.ErrorResult) proof.put(kind + "ImageFailure", result.throwable.javaClass.simpleName) } finally { loader.shutdown() } }
            }
        }
        File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "youtube-thumbnail-shapes-746.json").writeText(proof.toString(2))
    }
}
