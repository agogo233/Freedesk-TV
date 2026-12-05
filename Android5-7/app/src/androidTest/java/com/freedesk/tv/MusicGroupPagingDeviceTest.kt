package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MusicGroupPagingDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun seed(index: MusicIndex, location: MusicLocation, count: Int) {
        val run = index.begin(location, "")
        (0 until count).chunked(100).forEach { batch -> index.stage(run, batch.map { number ->
            val suffix = number.toString().padStart(4, '0'); val path = "song$suffix.wav"
            path to location.media(location.resolve(path), path).copy(title = "曲目$suffix", artist = "歌手$suffix",
                album = "专辑$suffix", albumArtist = "作品艺人", year = 2024)
        }) }
        index.finish(run.copy(status = "complete", processed = count), true)
    }
    private fun proof(name: String, fields: JSONObject) {
        File(context.filesDir, "music-group-$name.json").writeText(fields.put("status", "passed")
            .put("thirdPartyCodeExecuted", false).toString(2))
    }

    @Test fun moreThanThousandGroupsAreReachableWithStableIdentityAndFilteredCounts() {
        val dbName = "owned-music-group-pages.db"
        context.deleteDatabase(dbName)
        val store = LibraryStore(context, dbName)
        val registry = MusicLocations(context, store)
        val added = registry.add("webdav", "自有分组数据库")
        try {
            registry.settings(added.id).save(NasCredentials("https://example.org/owned/"))
            val location = registry.get(added.id); val index = MusicIndex(store)
            seed(index, location, 1105)
            val run = index.begin(location, "")
            val extras = listOf(
                Triple("Case", "相同艺人", 2024), Triple("case", "相同艺人", 2024),
                Triple("同名专辑", "艺人甲", 2020), Triple("同名专辑", "艺人甲", 2021), Triple("同名专辑", "艺人乙", 2020))
            index.stage(run, extras.mapIndexed { i, row ->
                val path = "extra$i.wav"
                path to location.media(location.resolve(path), path).copy(artist = "额外歌手", album = row.first, albumArtist = row.second, year = row.third)
            })
            index.finish(run.copy(status = "partial", processed = 5), true)
            val total = index.groupCount(location.id, "album")
            assertEquals(1110, total)
            val ascending = (0 until total step 100).flatMap { offset ->
                index.groups(location.id, "album", offset = offset).also { assertTrue(it.size <= 100) }
            }
            assertEquals(total, ascending.size); assertEquals(total, ascending.toSet().size)
            assertEquals(ascending.reversed(), (0 until total step 100).flatMap { index.groups(location.id, "album", descending = true, offset = it) })
            assertEquals(10, index.groups(location.id, "album", offset = 1100).size)
            assertTrue(index.groups(location.id, "album", offset = 1200).isEmpty())
            assertEquals(3, ascending.count { it.name == "同名专辑" })
            assertEquals(5, index.groupCount(location.id, "album", query = "专辑110"))
            assertEquals(5, index.groups(location.id, "album", query = "专辑110").size)
            assertEquals(1106, index.groupCount(location.id, "artist"))
            assertEquals(6, index.groups(location.id, "artist", offset = 1100).size)
            store.writableDatabase.execSQL("UPDATE music_tracks SET available=0 WHERE location_id=? AND album=?", arrayOf(location.id, "专辑1104"))
            assertEquals(total - 1, index.groupCount(location.id, "album", onlyAvailable = true))
            assertEquals(4, index.groupCount(location.id, "album", query = "专辑110", onlyAvailable = true))
            assertTrue(runCatching { index.groups(location.id, "album", offset = -1) }.isFailure)
            assertTrue(runCatching { index.groupCount(location.id, "untrusted-column") }.isFailure)
            proof("storage", JSONObject().put("albumGroups", total).put("pageMaximum", 100)
                .put("allPagesDistinctAndReachable", true).put("stableReverseSort", true)
                .put("sameNameReleasesKeptSeparate", true).put("filteredCountsMatchPages", true))
        } finally { registry.delete(added.id); store.close(); context.deleteDatabase(dbName) }
    }

    @Test fun touchPagingAndRemoteBackRestoreGroupPageAndFocus() = runBlocking<Unit> {
        val app = context.applicationContext as FreedeskApplication
        val registry = MusicLocations(context)
        val index = MusicIndex(app.library)
        // Remove only this test's unfinished fixture from the prior failed setup.
        registry.all().filter { it.name == "AAA自有分组分页" && it.root == "https://example.org/owned/" }.forEach {
            index.clear(it.id); registry.delete(it.id)
        }
        val added = registry.add("webdav", "AAA自有分组分页")
        registry.settings(added.id).save(NasCredentials("https://example.org/owned/"))
        var activity: MainActivity? = null
        fun find(label: String): AccessibilityNodeInfo? {
            instrumentation.uiAutomation.clearCache()
            fun walk(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                if (node == null) return null
                if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
                repeat(node.childCount) { walk(node.getChild(it))?.let { result -> return result } }
                return null
            }
            return walk(instrumentation.uiAutomation.rootInActiveWindow)
        }
        suspend fun waitFor(check: () -> Boolean) = withTimeout(8000) { while (!check()) delay(60) }
        fun tap(label: String) {
            val bounds = Rect(); requireNotNull(find(label)) { "Missing own control: $label" }.getBoundsInScreen(bounds)
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), bounds.exactCenterY(), 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
                try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
            }
        }
        fun focusedLabel(): String {
            instrumentation.uiAutomation.clearCache()
            val node = instrumentation.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            fun text(value: AccessibilityNodeInfo?): String = if (value == null) "" else buildString {
                value.text?.let { append(it) }; repeat(value.childCount) { append(text(value.getChild(it))) }
            }
            return text(node)
        }
        var phase = "准备快照"
        try {
            // Complete the owned snapshot before the UI indexer's startup cleanup inspects abandoned runs.
            seed(index, registry.get(added.id), 205)
            activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            withContext(Dispatchers.Main) { activity!!.setContent { androidx.tv.material3.MaterialTheme { MusicIndexBrowser({}, { _, _ -> }) } } }
            phase = "找到测试位置"; waitFor { find("索引位置 · AAA自有分组分页") != null }; tap("索引位置 · AAA自有分组分页")
            phase = "进入专辑"; waitFor { find("专辑") != null }; tap("专辑")
            phase = "第一页计数"; waitFor { find("第 1 / 3 页 · 共 205 组") != null }
            tap("下一页分组")
            val album = "专辑 · 专辑0100 · 作品艺人 · 2024 · 1 首"
            phase = "第二页读取"; waitFor { find("第 2 / 3 页 · 共 205 组") != null && find(album) != null }
            instrumentation.setInTouchMode(false)
            phase = "第二页焦点"; waitFor { focusedLabel() == album }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            phase = "遥控进入专辑"; waitFor { find("当前：专辑0100") != null }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            phase = "返回恢复页码焦点"; waitFor { find("第 2 / 3 页 · 共 205 组") != null && focusedLabel() == album }
            phase = "最后一页"; tap("下一页分组"); waitFor { find("第 3 / 3 页 · 共 205 组") != null }
            tap("下一页分组"); delay(200); assertNotNull(find("第 3 / 3 页 · 共 205 组"))
            phase = "排序回首页"; tap("当前视图升序"); waitFor { find("第 1 / 3 页 · 共 205 组") != null }
            assertNotNull(find("专辑 · 专辑0204 · 作品艺人 · 2024 · 1 首"))
            proof("ui", JSONObject().put("physicalTouchPagination", true).put("remoteOpenAndBack", true)
                .put("groupPageAndFocusRestored", true).put("lastPageDoesNotAdvance", true).put("sortResetsPage", true))
        } catch (failure: Throwable) {
            File(context.filesDir, "music-group-ui-failure.json").writeText(JSONObject().put("stage", phase).put("focused", focusedLabel()).toString(2))
            throw failure
        } finally {
            withContext(Dispatchers.Main) { activity?.finish() }
            index.clear(added.id); registry.delete(added.id)
        }
    }
}
