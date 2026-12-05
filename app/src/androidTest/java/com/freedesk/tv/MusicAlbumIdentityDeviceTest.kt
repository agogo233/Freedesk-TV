package com.freedesk.tv

import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MusicAlbumIdentityDeviceTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val album = "000自有同名专辑"
    private fun seed(index: MusicIndex, location: MusicLocation, other: Boolean = false) {
        val rows = if (other) listOf(Triple("b.wav", "000乙来源歌曲", 1 to 1)) else listOf(
            Triple("02.wav", "000甲第二曲", 1 to 2), Triple("01.wav", "000甲第一曲", 1 to 1),
            Triple("d2.wav", "000甲第二碟", 2 to 1))
        val songs = rows.map { (path, title, order) -> path to location.media(location.resolve(path), path).copy(
            title = title, artist = "自有歌手", album = album, albumArtist = "自有专辑艺人", year = 2026, discNumber = order.first, trackNumber = order.second) }
        val unknown = "unknown.wav" to location.media(location.resolve("unknown.wav"), "unknown.wav").copy(title = "000未知歌手曲", artist = "")
        val run = index.begin(location, "")
        index.stage(run, songs + if (other) emptyList() else listOf(unknown))
        index.finish(run.copy(status = "complete"), true)
    }

    @Test fun sameNamedAlbumsStayInTheirSourceAndUnknownArtistAndFilenameFallbackRemainReachable() {
        val db = "owned-album-identity.db"; context.deleteDatabase(db)
        val store = LibraryStore(context, db); val registry = MusicLocations(context, store); val index = MusicIndex(store)
        val a = registry.add("webdav", "自有甲"); val b = registry.add("webdav", "自有乙")
        try {
            registry.settings(a.id).save(NasCredentials("https://example.org/owned/a/"))
            registry.settings(b.id).save(NasCredentials("https://example.org/owned/b/"))
            val first = registry.get(a.id); val second = registry.get(b.id)
            seed(index, first); seed(index, second, true)
            val groups = index.groups("*", "album")
            assertEquals(2, groups.size); assertEquals(setOf(a.id, b.id), groups.map { it.locationId }.toSet())
            assertEquals(2, index.groupCount("*", "album")); assertEquals(groups.reversed(), index.groups("*", "album", descending = true))
            val group = groups.single { it.locationId == a.id }
            val rows = index.page("*", album = group.name, albumArtist = group.secondary, albumYear = group.year, albumLocation = group.locationId, sort = "album")
            assertEquals(listOf("000甲第一曲", "000甲第二曲", "000甲第二碟"), rows.map { it.media.title })
            assertTrue(rows.all { it.media.sourceId == a.id })
            assertTrue(runCatching { index.page("*", album = album, albumArtist = "自有专辑艺人", albumYear = 2026) }.isFailure)
            val unknown = index.groups("*", "artist").single { it.name.isEmpty() }
            assertEquals(1, unknown.count); assertEquals("000未知歌手曲", index.page("*", artist = "").single().media.title)
            val run = index.begin(first, "")
            index.stage(run, listOf("z.wav" to "A标题", "a.wav" to "Z标题").map { (path, title) ->
                path to first.media(first.resolve(path), path).copy(title = title, album = "缺少曲序")
            }); index.finish(run.copy(status = "partial"), true)
            assertEquals(listOf("a.wav", "z.wav"), index.page(a.id, album = "缺少曲序", sort = "album").map { it.path })
            registry.delete(b.id)
            assertEquals(2, index.groupCount("*", "album", query = album))
            assertEquals(1, index.groups("*", "album", query = album).single { it.locationId == b.id }.count)
            File(context.filesDir, "music-album-identity-contract.json").writeText(JSONObject().put("status", "passed")
                .put("sameAlbumAcrossSourcesSeparated", true).put("albumQueryRequiresSourceIdentity", true)
                .put("discThenTrackAndFilenameFallback", true).put("unknownArtistReachable", true)
                .put("deletedSourceOfflineAlbumIdentityRetained", true).toString(2))
        } finally { registry.all().filter { it.id in setOf(a.id, b.id) }.forEach { registry.delete(it.id) }; store.close(); context.deleteDatabase(db) }
    }

    @Test fun actualAllLocationsAlbumOpenBackAndUnknownArtistPreserveSourceFocus() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication; val registry = MusicLocations(context); val index = MusicIndex(app.library)
        val a = registry.add("webdav", "000自有专辑甲"); val b = registry.add("webdav", "000自有专辑乙")
        var activity: MainActivity? = null
        fun nodes(): List<AccessibilityNodeInfo> {
            inst.uiAutomation.clearCache(); val all = mutableListOf<AccessibilityNodeInfo>()
            fun read(node: AccessibilityNodeInfo?) { if (node == null) return; all += node; repeat(node.childCount) { read(node.getChild(it)) } }
            read(inst.uiAutomation.rootInActiveWindow); return all
        }
        fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: buildString { repeat(node.childCount) { node.getChild(it)?.let { append(label(it)) } } }
        suspend fun waitText(text: String) = withTimeout(8000) { while (nodes().none { it.text?.toString() == text && it.isVisibleToUser }) delay(50) }
        suspend fun click(text: String) {
            waitText(text); var node = nodes().first { it.text?.toString() == text && it.isVisibleToUser }
            while (!node.isClickable) node = node.parent ?: error("Missing action $text")
            assertTrue(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)); delay(200)
        }
        suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(200) }
        val firstLabel = "专辑 · $album · 000自有专辑甲 · 自有专辑艺人 · 2026 · 3 首"
        val secondLabel = "专辑 · $album · 000自有专辑乙 · 自有专辑艺人 · 2026 · 1 首"
        try {
            registry.settings(a.id).save(NasCredentials("https://example.org/owned/a/")); registry.settings(b.id).save(NasCredentials("https://example.org/owned/b/"))
            seed(index, registry.get(a.id)); seed(index, registry.get(b.id), true)
            inst.setInTouchMode(false)
            activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme(colorScheme = androidx.tv.material3.darkColorScheme(primary = Amber, onPrimary = androidx.compose.ui.graphics.Color(0xFF15120E), background = androidx.compose.ui.graphics.Color(0xFF15120E), onBackground = Ink, surface = androidx.compose.ui.graphics.Color(0xFF24211D), onSurface = Ink)) {
                androidx.compose.runtime.CompositionLocalProvider(androidx.tv.material3.LocalContentColor provides Ink) { MusicIndexBrowser({}, { _, _ -> }) }
            } } }
            click("全部位置 · 跨本地与网络曲库"); click("专辑")
            waitText(firstLabel); waitText(secondLabel)
            click(firstLabel); waitText("当前：$album · 000自有专辑甲")
            assertTrue(nodes().any { it.text?.toString()?.startsWith("播放 · 000甲第一曲") == true })
            assertFalse(nodes().any { it.text?.toString()?.startsWith("播放 · 000乙来源歌曲") == true })
            key(KeyEvent.KEYCODE_BACK)
            withTimeout(5000) { while (nodes().firstOrNull { it.isFocused }?.let(::label) != firstLabel) delay(50) }
            click(secondLabel); waitText("当前：$album · 000自有专辑乙")
            assertTrue(nodes().any { it.text?.toString()?.startsWith("播放 · 000乙来源歌曲") == true })
            assertFalse(nodes().any { it.text?.toString()?.startsWith("播放 · 000甲第一曲") == true })
            click("返回索引位置")
            click("索引位置 · 000自有专辑甲")
            waitText("专辑 · $album · 自有专辑艺人 · 2026 · 3 首")
            click("歌手"); click("歌手 · 未知歌手 · 1 首"); waitText("当前：未知歌手")
            assertTrue(nodes().any { it.text?.toString()?.startsWith("播放 · 000未知歌手曲") == true })
            key(KeyEvent.KEYCODE_BACK); waitText("歌手 · 未知歌手 · 1 首")
            inst.uiAutomation.takeScreenshot()?.let { image -> File(context.filesDir, "music-album-identity-ui.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; image.recycle() }
            File(context.filesDir, "music-album-identity-ui.json").writeText(JSONObject().put("status", "passed")
                .put("allLocationAlbumCardsNameTheirSource", true).put("openingEachAlbumDoesNotMixSources", true)
                .put("remoteBackRestoresCorrectSourceAlbumFocus", true).put("returnToLocationsClearsOldAlbumScope", true)
                .put("unknownArtistOpensAndReturnsAsGroup", true).put("fixturePlaybackOrNetworkExecuted", false).toString(2))
        } finally {
            withContext(Dispatchers.Main) { activity?.finish() }
            listOf(a.id, b.id).forEach { index.clear(it); registry.delete(it) }
        }
    }
}
