package com.freedesk.tv

import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class YouTubeSettingsDeviceTest {
    @Test fun ownedSearchHistorySupportsDisableDeleteClearAndSelection() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val settings = YouTubeSettings(context, "youtube-owned-search-738")
        settings.rememberSearch("Owned science"); settings.rememberSearch("Owned music")
        var selected = ""; val visible = mutableStateOf(true)
        try {
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                if (visible.value) YouTubeSearchHistoryDialog(settings, close = { visible.value = false }, select = { selected = it })
            } } }
            waitFor("history focus") { focused("记录搜索历史：开启") }
            key(KeyEvent.KEYCODE_DPAD_CENTER); waitFor("disabled") { focused("记录搜索历史：关闭") }
            settings.rememberSearch("Must not record"); assertEquals(listOf("Owned music", "Owned science"), settings.searchHistory())
            click("Owned science"); assertEquals("Owned science", selected)
            click("删除Owned science"); assertEquals(listOf("Owned music"), settings.searchHistory())
            click("清空搜索历史"); assertTrue(settings.searchHistory().isEmpty())
            click("记录搜索历史：关闭"); settings.rememberSearch("Owned new")
            assertEquals(listOf("Owned new"), YouTubeSettings(context, "youtube-owned-search-738").searchHistory())
            click("关闭搜索历史"); assertFalse(visible.value)
            File(context.filesDir, "youtube-owned-search-history-738.json").writeText(JSONObject().put("status", "passed")
                .put("disableBlocksNewRecords", true).put("selectedRecord", true).put("deleteAndClear", true).put("credentialsRead", false).toString(2))
        } finally { inst.runOnMainSync { activity.finish() }; context.getSharedPreferences("youtube-owned-search-738", 0).edit().clear().commit() }
    }
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val context = inst.targetContext
    private fun nodes(): List<AccessibilityNodeInfo> {
        val rows = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) { if (node != null) { node.refresh(); rows += node; repeat(node.childCount) { visit(node.getChild(it)) } } }
        if (android.os.Build.VERSION.SDK_INT >= 33) inst.uiAutomation.clearCache()
        visit(inst.uiAutomation.rootInActiveWindow); return rows
    }
    private fun label(node: AccessibilityNodeInfo): String = node.text?.toString() ?: node.contentDescription?.toString()
        ?: (0 until node.childCount).mapNotNull { node.getChild(it) }.joinToString("") { label(it) }
    private fun focused(text: String) = nodes().any { it.isFocused && label(it) == text }
    private suspend fun waitFor(stage: String, condition: () -> Boolean) {
        withTimeoutOrNull(15000) { while (!condition()) delay(100); true } ?: error("$stage. Focus=${nodes().filter { it.isFocused }.map(::label)}")
    }
    private suspend fun key(code: Int) { inst.sendKeyDownUpSync(code); delay(160) }
    private suspend fun choose(text: String) {
        repeat(40) { if (focused(text)) { key(KeyEvent.KEYCODE_DPAD_CENTER); return }; key(KeyEvent.KEYCODE_DPAD_DOWN) }
        error("Unavailable owned setting: $text")
    }
    private suspend fun click(text: String) {
        repeat(16) {
            var node = nodes().firstOrNull { label(it) == text }
            if (node != null) {
                while (!node!!.isClickable) node = requireNotNull(node!!.parent)
                assertTrue(node!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)); delay(100); return
            }
            nodes().filter { it.isScrollable }.maxByOrNull { n -> android.graphics.Rect().also(n::getBoundsInScreen).let { r -> r.width().toLong() * r.height() } }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            delay(100)
        }
        error("Missing owned settings action: $text")
    }

    @Test fun ownedGroupsPersistLanguagesControlsAndChannelOverrides() = runBlocking<Unit> {
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        inst.setInTouchMode(false)
        val settings = YouTubeSettings(context, "youtube-owned-module-737")
        val visible = mutableStateOf(true); var cacheCleared = false
        val channelId = "UC" + "a".repeat(22)
        try {
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                if (visible.value) YouTubeModuleSettings(settings, close = { visible.value = false }, cachedItems = { 7 }, clearCache = { cacheCleared = true }, checkNetwork = { "Owned connection checked" })
            } } }
            waitFor("settings root") { focused("常规与目录") }
            assertTrue(listOf("常规与目录", "播放与画面", "字幕与音轨", "遥控与控制条", "账号与本机资料", "网络与诊断").all { name -> nodes().any { it.text?.toString() == name } })
            choose("字幕与音轨")
            waitFor("subtitle group") { focused("默认字幕：关闭") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
            choose("字幕优先语言：来源默认")
            waitFor("language focus") { focused("中文") }; click("英语"); click("中文"); click("上移中文")
            assertEquals(listOf("zh", "en"), settings.captionLanguages())
            click("返回设置"); waitFor("back to subtitle group") { focused("默认字幕：开启") }
            choose("音轨优先语言：来源默认"); waitFor("audio languages") { focused("中文") }; click("日语")
            assertEquals(listOf("ja"), settings.audioLanguages()); key(KeyEvent.KEYCODE_BACK)
            waitFor("back from audio") { focused("默认字幕：开启") }; key(KeyEvent.KEYCODE_BACK)
            waitFor("root again") { focused("常规与目录") }; choose("播放与画面")
            waitFor("playback group") { focused("默认画质：来源默认") }; choose("默认完整格式：来源默认")
            waitFor("format editor") { focused("画质高度：720p") }; choose("应用默认完整格式")
            assertEquals(720, settings.preferredHeight()); assertEquals("720|30||avc1", settings.preferredFormat())
            waitFor("format saved") { focused("默认画质：720p（保留已选完整格式）") }; choose("默认倍速：1.0×")
            assertEquals(1.25f, settings.playbackSpeed(), .01f); key(KeyEvent.KEYCODE_BACK)
            waitFor("root for controls") { focused("常规与目录") }; choose("遥控与控制条")
            waitFor("controls group") { focused("快进步长：10秒") }; choose("快进快退按钮：显示")
            assertFalse(settings.controlVisible("seek")); choose("恢复控制条默认")
            assertTrue(settings.controlVisible("seek")); assertTrue(settings.controlVisible("pause"))
            key(KeyEvent.KEYCODE_BACK); waitFor("root for general") { focused("常规与目录") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("startup") { focused("启动栏目：首页") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals("音乐", settings.startSection()); choose("滚动自动加载下一批：开启")
            assertFalse(settings.autoLoad()); choose("首页专题显隐与顺序")
            waitFor("topic editor") { focused("2. 新闻") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertFalse("news" in settings.homeTopicIds()); assertEquals("default", settings.homeTopicIds().first())
            key(KeyEvent.KEYCODE_BACK); waitFor("general restored") { focused("启动栏目：音乐") }; key(KeyEvent.KEYCODE_BACK)
            waitFor("root for network") { focused("常规与目录") }; choose("网络与诊断")
            waitFor("network") { focused("检查Google与YouTube连接") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("owned network response") { nodes().any { it.text?.toString() == "Owned connection checked" } }
            choose("清理目录及播放准备缓存（7个目录条目）"); assertTrue(cacheCleared)
            key(KeyEvent.KEYCODE_BACK); waitFor("final root") { focused("常规与目录") }; choose("关闭设置")
            waitFor("settings dismissed") { !visible.value }
            val restored = YouTubeSettings(context, "youtube-owned-module-737")
            assertEquals(listOf("zh", "en"), restored.captionLanguages()); assertEquals("音乐", restored.startSection())
            assertFalse(restored.autoLoad()); assertEquals("720|30||avc1", restored.preferredFormat())
            settings.saveCaptionsEnabled(false)
            withContext(Dispatchers.Main) { activity.setContent { androidx.tv.material3.MaterialTheme {
                YouTubeModuleSettings(settings, close = {}, channelId = channelId, channelTitle = "Owned channel")
            } } }
            waitFor("channel group") { focused("本频道倍速：使用全局") }; key(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("channel speed saved") { settings.playbackPreference(channelId).speed == .5f }
            choose("本频道字幕：使用全局")
            waitFor("channel captions saved") { settings.playbackPreference(channelId).captions }
            assertEquals(.5f, settings.playbackPreference(channelId).speed, .01f); assertTrue(settings.playbackPreference(channelId).captions)
            assertFalse(settings.playbackPreference().captions); assertEquals(1.25f, settings.playbackPreference().speed, .01f)
            choose("本频道全部使用全局设置")
            waitFor("channel reset saved") { settings.playbackPreference() == settings.playbackPreference(channelId) }
            assertEquals(settings.playbackPreference(), settings.playbackPreference(channelId))
            File(context.filesDir, "youtube-owned-module-settings-737.json").writeText(JSONObject().put("status", "passed").put("sixGroups", true)
                .put("languageOrderPersists", true).put("homeTopicAndStartupPersist", true).put("controlsReset", true)
                .put("hierarchicalBack", true).put("channelOverridesDoNotChangeGlobal", true).put("realCredentialsUsed", false).toString(2))
        } finally { inst.runOnMainSync { activity.finish() }; context.getSharedPreferences("youtube-owned-module-737", 0).edit().clear().commit() }
    }

    @Test fun ownedWriteSettingsForColdProcessRead() {
        context.getSharedPreferences("youtube-owned-cold-737", 0).edit().clear().commit()
        val settings = YouTubeSettings(context, "youtube-owned-cold-737")
        settings.saveStartSection("音乐"); settings.saveCaptionLanguages(listOf("zh-Hant", "en")); settings.saveAudioLanguages(listOf("ja", "en"))
        settings.saveCaptionsEnabled(true); settings.saveAutoLoad(false); settings.saveControlVisible("seek", false)
        settings.saveHomeTopicIds(listOf("default", "technology", "news")); settings.savePlaybackSpeed(1.25f)
        settings.savePreferredHeight(1080); settings.savePreferredFormat(TvDefaultFormat(1080, 60, "", "avc1").option())
        settings.saveChannelPreference("UC" + "b".repeat(22), TvChannelPreference(.75f, false, emptyList()))
        File(context.filesDir, "youtube-owned-cold-settings-737.json").writeText(JSONObject().put("status", "prepared").put("writerPid", android.os.Process.myPid()).put("realCredentialsUsed", false).toString(2))
    }

    @Test fun ownedColdProcessReadsAllSettingGroups() {
        val file = File(context.filesDir, "youtube-owned-cold-settings-737.json")
        val proof = JSONObject(file.readText())
        try {
            assertNotEquals(proof.getInt("writerPid"), android.os.Process.myPid())
            val settings = YouTubeSettings(context, "youtube-owned-cold-737")
            assertEquals("音乐", settings.startSection()); assertTrue(settings.captionsEnabled())
            assertEquals(listOf("zh-hant", "en"), settings.captionLanguages()); assertEquals(listOf("ja", "en"), settings.audioLanguages())
            assertEquals(listOf("default", "technology", "news"), settings.homeTopicIds()); assertFalse(settings.autoLoad()); assertFalse(settings.controlVisible("seek"))
            assertEquals("1080|60||avc1", settings.preferredFormat()); assertEquals(1080, settings.preferredHeight())
            assertEquals(1.25f, settings.playbackSpeed(), .01f)
            assertEquals(TvChannelPreference(.75f, false, emptyList()), settings.channelPreference("UC" + "b".repeat(22)))
            proof.put("status", "passed").put("readerPid", android.os.Process.myPid()).put("differentProcess", true).put("allSettingGroupsRestored", true)
        } finally { context.getSharedPreferences("youtube-owned-cold-737", 0).edit().clear().commit(); file.writeText(proof.toString(2)) }
    }
}
