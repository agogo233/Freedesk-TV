package com.freedesk.tv

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercises local settings without contacting sources. */
class SettingsRowsDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun firstPreferenceReadsLeaveTheMainThreadResponsive() {
        val activity = rule.activity
        val subtitleName = "owned-reader-subtitle-${System.nanoTime()}"
        val updatesName = "owned-reader-updates-${System.nanoTime()}"
        val subtitle = activity.getSharedPreferences(subtitleName, 0)
        val updates = activity.getSharedPreferences(updatesName, 0)
        val feed = "https://127.0.0.1/offline-fixture.json"
        val main = Handler(Looper.getMainLooper())
        val probe = org.json.JSONObject()
        val subtitleRead = SlowSettingRead()
        val updateRead = SlowSettingRead()
        val wrapped = object : ContextWrapper(activity) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = when (name) {
                "subtitle" -> object : SharedPreferences by subtitle {
                    override fun getInt(key: String, defValue: Int): Int {
                        if (key == "fontSizeSp") subtitleRead.pauseOnce()
                        return subtitle.getInt(key, defValue)
                    }
                }
                "updates" -> object : SharedPreferences by updates {
                    override fun getString(key: String, defValue: String?): String? {
                        if (key == "feed") updateRead.pauseOnce()
                        return updates.getString(key, defValue)
                    }
                }
                else -> super.getSharedPreferences(name, mode)
            }
        }
        fun open(group: String, read: SlowSettingRead): Long {
            // Compose tests drive the frame clock while the measuring thread holds the read.
            val interaction = CompletableFuture.runAsync {
                rule.onNode(hasText(group) and hasClickAction()).performScrollTo().performClick()
                rule.waitForIdle()
            }
            if (!read.entered.await(8, TimeUnit.SECONDS)) {
                interaction.get(5, TimeUnit.SECONDS)
                error("$group never requested its preferences")
            }
            val start = SystemClock.elapsedRealtime()
            val heartbeat = CompletableFuture<Long>()
            main.post { heartbeat.complete(SystemClock.elapsedRealtime() - start) }
            try {
                SystemClock.sleep(750)
            } finally {
                read.release.countDown()
            }
            val delay = heartbeat.get(5, TimeUnit.SECONDS)
            interaction.get(5, TimeUnit.SECONDS)
            probe.put(group, org.json.JSONObject().put("mainHeartbeatMs", delay)
                .put("mainThreadReads", read.mainReads.get()).put("injectedHoldMs", 750))
            return delay
        }
        try {
            assertTrue(subtitle.edit().putInt("fontSizeSp", 32).commit())
            assertTrue(updates.edit().putString("feed", feed).commit())
            rule.runOnUiThread { activity.setContent {
                CompositionLocalProvider(LocalContext provides wrapped) {
                    val model = ViewModelProvider(activity)[AppModel::class.java]
                    FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
                }
            } }
            val playbackDelay = open("播放", subtitleRead)
            rule.waitUntil(5_000) { rule.onAllNodesWithText("默认音轨语言（下次打开影视／直播生效）").fetchSemanticsNodes().isNotEmpty() }
            val content = rule.onNodeWithTag("settings-content")
            content.performScrollToNode(hasText("32") and hasClickAction())
            rule.onNode(hasText("32") and hasClickAction()).assertIsSelected()
            content.performScrollToNode(hasText("兼容显示：关") or hasText("兼容显示：开"))
            val updateDelay = open("更新", updateRead)
            rule.waitUntil(5_000) { rule.onAllNodesWithText(feed).fetchSemanticsNodes().isNotEmpty() ||
                rule.onAllNodesWithText("手动 APK 更新").fetchSemanticsNodes().isNotEmpty() }
            val updateStartsAtTop = rule.onAllNodesWithText("应用更新").fetchSemanticsNodes().isNotEmpty()
            content.performScrollToNode(hasText(feed))
            rule.onNodeWithText(feed).assertIsDisplayed()
            probe.put("updateStartsAtTop", updateStartsAtTop)
            File(activity.filesDir, "settings-first-read.json").writeText(probe.toString(2))
            assertEquals("Preference reads must run off Android's main thread", 0, subtitleRead.mainReads.get() + updateRead.mainReads.get())
            assertTrue("Main callbacks during deliberately blocked reads: $probe", playbackDelay < 750 && updateDelay < 750)
            assertTrue("Opening Updates should show its header after scrolling Playback", updateStartsAtTop)
        } finally {
            subtitleRead.release.countDown()
            updateRead.release.countDown()
            rule.runOnUiThread { activity.setContent {} }
            activity.deleteSharedPreferences(subtitleName)
            activity.deleteSharedPreferences(updatesName)
        }
    }

    private class SlowSettingRead {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mainReads = AtomicInteger()
        private val calls = AtomicInteger()

        fun pauseOnce() {
            if (Looper.myLooper() == Looper.getMainLooper()) mainReads.incrementAndGet()
            if (calls.getAndIncrement() == 0) {
                entered.countDown()
                check(release.await(8, TimeUnit.SECONDS))
            }
        }
    }

    @Test fun playbackSettingsRetainConfirmedSelectionDuringSlowFailedSave() {
        val activity = rule.activity
        val name = "owned-subtitle-${System.nanoTime()}"
        val raw = activity.getSharedPreferences(name, 0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = AtomicInteger()
        val mainWrites = AtomicInteger()
        val delayed = object : SharedPreferences by raw {
            override fun edit(): SharedPreferences.Editor {
                val delegate = raw.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                        delegate.putInt(key, value)
                        return this
                    }
                    override fun commit(): Boolean {
                        if (Looper.myLooper() == Looper.getMainLooper()) mainWrites.incrementAndGet()
                        val attempt = writes.getAndIncrement()
                        val result = delegate.commit()
                        if (attempt != 0) return result
                        check(result)
                        entered.countDown()
                        check(release.await(8, TimeUnit.SECONDS))
                        return false
                    }
                }
            }
        }
        val wrapped = object : ContextWrapper(activity) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "subtitle") delayed else super.getSharedPreferences(name, mode)
        }
        val reader = PlaybackPreferences(wrapped)
        fun openSettings() = rule.runOnUiThread {
            activity.setContent {
                CompositionLocalProvider(LocalContext provides wrapped) {
                    val model = ViewModelProvider(activity)[AppModel::class.java]
                    FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
                }
            }
        }
        fun node(label: String): SemanticsNodeInteraction {
            rule.onNodeWithTag("settings-content").performScrollToNode(hasText(label))
            return rule.onNodeWithText(label).assertIsDisplayed()
        }
        fun selectPlayback() {
            rule.onNode(hasText("播放") and hasClickAction()).performScrollTo().performClick()
            rule.waitUntil(5_000) { rule.onAllNodesWithText("默认音轨语言（下次打开影视／直播生效）").fetchSemanticsNodes().isNotEmpty() }
        }
        try {
            openSettings()
            selectPlayback()
            node("27").assertIsSelected()
            node("32").performClick()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val start = SystemClock.elapsedRealtime()
            val heartbeat = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
            assertTrue(heartbeat.await(1500, TimeUnit.MILLISECONDS))
            val responsiveMs = SystemClock.elapsedRealtime() - start
            node("正在保存播放设置…")
            node("27").assertIsSelected()
            node("24").performClick()
            assertEquals(32, raw.getInt("fontSizeSp", 27))
            assertEquals(27, reader[PlaybackPreferences.subtitleSize])
            SystemClock.sleep((750 - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
            release.countDown()
            rule.waitUntil(8000) { !rule.onAllNodesWithText("播放设置保存失败，请重试").fetchSemanticsNodes().isEmpty() ||
                !raw.contains("fontSizeSp") }
            node("播放设置保存失败，请重试")
            assertFalse(raw.contains("fontSizeSp"))
            assertEquals(2, writes.get())
            node("32").performClick()
            rule.waitUntil(8000) { reader[PlaybackPreferences.subtitleSize] == 32 }
            node("32").assertIsSelected()
            assertEquals(3, writes.get())
            assertEquals(0, mainWrites.get())
            File(activity.filesDir, "main-playback-settings-slow-io.json").writeText(org.json.JSONObject()
                .put("minimumHoldMs", 750).put("mainHeartbeatMs", responsiveMs).put("mainThreadWrites", mainWrites.get())
                .put("oldValueVisibleUntilCommit", true).put("rollbackRetry", true).put("duplicateWhileSavingIgnored", true).toString(2))
        } finally {
            release.countDown()
            rule.runOnUiThread { activity.setContent {} }
            reader.enqueue(PlaybackPreferences.subtitleSize) { it }.get(5, TimeUnit.SECONDS)
            activity.deleteSharedPreferences(name)
        }
    }

    @Test fun fourThemesStayAppliedAcrossSettingsRecreation() {
        val activity = rule.activity
        val original = DisplaySettingsStore.read(activity)
        fun showSettings() = rule.runOnUiThread {
            activity.setContent {
                val model = ViewModelProvider(activity)[AppModel::class.java]
                FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
            }
        }
        fun swatch(season: TvSeason): SemanticsNodeInteraction {
            rule.onNodeWithTag("settings-content").performScrollToNode(hasText(season.title))
            return rule.onNode(hasText(season.title) and hasClickAction())
        }
        try {
            showSettings()
            TvSeason.entries.forEach { season ->
                swatch(season).performClick()
                rule.waitUntil(5_000) { DisplaySettingsStore.read(activity).season == season }
                swatch(season).assertIsSelected()
                val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
                File(activity.filesDir, "theme-${season.id}.png").outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            showSettings()
            swatch(TvSeason.WINTER).assertIsSelected()
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            DisplaySettingsStore.saveSeason(activity, original)
            activity.getSharedPreferences("display", 0).edit().putString("season", original.season.id).commit()
        }
    }

    @Test fun appearanceTouchScrollKeepsRecoveryAvailableAtLargeText() {
        val activity = rule.activity
        val original = DisplaySettingsStore.read(activity)
        val preferences = activity.getSharedPreferences("display", 0)
        val previous = preferences.all
        preferences.edit().putInt("textScale", 200).commit()
        try {
            rule.runOnUiThread { activity.setContent {
                val model = ViewModelProvider(activity)[AppModel::class.java]
                FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
            } }
            val content = rule.onNodeWithTag("settings-content")
            fun offset() = content.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            val initial = offset()
            content.performTouchInput { swipeUp(durationMillis = 420) }
            rule.waitForIdle()
            val afterSwipe = offset()
            assertTrue("An upward gesture should scroll the appearance page: $initial → $afterSwipe", afterSwipe > initial)
            content.performTouchInput { swipeDown(durationMillis = 420) }
            rule.waitForIdle()
            assertTrue("A downward gesture should scroll back towards the recovery action", offset() < afterSwipe)
            val newInset = if (preferences.getInt("safeInset", 0) == 16) 32 else 16
            content.performScrollToNode(hasText("安全边距") and hasClickAction())
            rule.onNode(hasText("安全边距") and hasClickAction()).performTouchInput { click() }
            val inDialog = hasAnyAncestor(isDialog())
            val options = rule.onNode(inDialog and SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            options.performScrollToNode(hasText("${newInset}dp"))
            rule.onNode(inDialog and hasText("${newInset}dp") and hasClickAction()).performTouchInput { click() }
            rule.waitUntil(5_000) { preferences.getInt("safeInset", 0) == newInset }
            rule.onNode(hasText("安全边距") and hasClickAction()).assertIsDisplayed().assert(hasText("${newInset}dp"))
            content.performScrollToNode(hasText("恢复默认显示"))
            rule.onNodeWithText("恢复默认显示").assertIsDisplayed().performTouchInput { click() }
            rule.waitUntil(5_000) { preferences.getInt("textScale", 0) == 100 }
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            DisplaySettingsStore.saveSeason(activity, original)
            val restore = preferences.edit().clear()
            previous.forEach { (key, value) ->
                when (value) {
                    is Int -> restore.putInt(key, value)
                    is Boolean -> restore.putBoolean(key, value)
                    is String -> restore.putString(key, value)
                }
            }
            restore.commit()
        }
    }

    @Test fun preferencesOpenWithTheirGroupAndRetainTheUpdateDraft() {
        val activity = rule.activity
        val groups = setOf("playback", "subtitle", "live", "updates")
        val opened = CopyOnWriteArrayList<String>()
        val prefix = "owned-settings-${java.util.UUID.randomUUID()}-"
        fun owned(name: String) = activity.getSharedPreferences(prefix + name, 0)
        val initialFeed = "https://127.0.0.1/fixture-update.json"
        val draftFeed = "https://127.0.0.1/draft-update.json"
        val wrapped = object : ContextWrapper(activity) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                if (name !in groups) return super.getSharedPreferences(name, mode)
                opened += name
                return owned(name)
            }
        }
        fun openedExactly(vararg names: String) {
            rule.runOnIdle { assertEquals(names.sorted(), opened.sorted()) }
        }
        fun select(name: String) = rule.onNode(hasText(name) and hasClickAction()).performScrollTo().performClick()
        fun show(label: String) {
            rule.onNodeWithTag("settings-content").performScrollToNode(hasText(label))
            rule.onNodeWithText(label).assertIsDisplayed()
        }
        try {
            assertTrue(owned("playback").edit().putBoolean("autoNext", false).commit())
            assertTrue(owned("live").edit().putBoolean("previewMute", true).commit())
            assertTrue(owned("subtitle").edit().putInt("fontSizeSp", 32).commit())
            assertTrue(owned("updates").edit().putString("feed", initialFeed).commit())
            rule.runOnUiThread { activity.setContent {
                CompositionLocalProvider(LocalContext provides wrapped) {
                    val model = ViewModelProvider(activity)[AppModel::class.java]
                    FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
                }
            } }
            show("字号")
            openedExactly()
            select("播放")
            rule.waitUntil(5_000) { rule.onAllNodesWithText("默认音轨语言（下次打开影视／直播生效）").fetchSemanticsNodes().isNotEmpty() }
            show("32")
            rule.onNodeWithText("32").assertIsSelected()
            show("自动下一集：关")
            show("直播预览静音：开")
            openedExactly("playback", "subtitle", "live")
            select("更新")
            rule.waitUntil(5_000) { rule.onAllNodesWithText("稳定渠道").fetchSemanticsNodes().isNotEmpty() }
            show(initialFeed)
            rule.onNodeWithText(initialFeed).performClick()
            rule.onNode(hasSetTextAction()).performTextReplacement(draftFeed)
            rule.onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Back) }
            select("外观")
            select("更新")
            show(draftFeed)
            openedExactly("playback", "subtitle", "live", "updates")
            assertEquals(initialFeed, owned("updates").getString("feed", null))
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            groups.forEach { activity.deleteSharedPreferences(prefix + it) }
        }
    }

    @Test fun sourceFiltersRemainReachableAndSelectableAtLargeText() {
        val preferences = rule.activity.getSharedPreferences("display", 0)
        val oldScale = preferences.getInt("textScale", 100)
        val hadScale = preferences.contains("textScale")
        val source = Source("owned-ready", "Owned ready", "", 1)
        val disabled = source.copy(id = "owned-disabled", name = "Owned disabled", enabled = false)
        val labels = SourceResultFilter.entries.map { it.label }
        try {
            rule.runOnUiThread { rule.activity.setContent {} }
            rule.waitForIdle()
            preferences.edit().putInt("textScale", 200).commit()
            rule.runOnUiThread { rule.activity.setContent {
                val model = ViewModelProvider(rule.activity)[AppModel::class.java]
                FreedeskApp(AppState(page = "来源", sources = listOf(source, disabled)), model, null, {}, {}, {}, {}, 0)
            } }
            rule.waitUntil(10_000) { rule.activity.hasWindowFocus() }
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
            val all = rule.onNodeWithText(labels.first())
            all.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus) { it() }
            all.assertIsFocused().assertIsSelected()
            labels.zipWithNext().forEach { (from, to) ->
                rule.onNodeWithText(from).performKeyInput { pressKey(Key.DirectionRight) }
                val next = rule.onNodeWithText(to).assertIsFocused().assertIsDisplayed()
                if (to == SourceResultFilter.DISABLED.label) {
                    next.performKeyInput { pressKey(Key.DirectionCenter) }
                    next.assertIsSelected()
                    rule.waitUntil(5_000) { rule.onAllNodesWithText("显示 1 / 2 个来源").fetchSemanticsNodes().size == 1 }
                }
            }
            labels.reversed().zipWithNext().forEach { (from, to) ->
                rule.onNodeWithText(from).performKeyInput { pressKey(Key.DirectionLeft) }
                rule.onNodeWithText(to).assertIsFocused().assertIsDisplayed()
            }
            all.performKeyInput { pressKey(Key.DirectionCenter) }
            all.assertIsSelected()
            rule.waitUntil(5_000) { rule.onAllNodesWithText("显示 2 / 2 个来源").fetchSemanticsNodes().size == 1 }
        } finally {
            rule.runOnUiThread { rule.activity.setContent {} }
            val restore = preferences.edit()
            if (hadScale) restore.putInt("textScale", oldScale) else restore.remove("textScale")
            restore.commit()
        }
    }

    @Test fun fixedAppearanceRowsRemainReachableAtNormalAndLargeText() {
        val preferences = rule.activity.getSharedPreferences("display", 0)
        val home = rule.activity.getSharedPreferences("home", 0)
        val oldScale = preferences.getInt("textScale", 100)
        val hadScale = preferences.contains("textScale")
        val oldCompact = preferences.getBoolean("compactLayout", false)
        val hadCompact = preferences.contains("compactLayout")
        val oldMotion = preferences.getBoolean("reduceMotion", false)
        val hadMotion = preferences.contains("reduceMotion")
        val oldLowPower = preferences.getBoolean("lowPower", false)
        val hadLowPower = preferences.contains("lowPower")
        val testModes = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("testStaticFocusModes") == "true"
        val proof = org.json.JSONArray()
        val summaryGeometry = org.json.JSONArray()
        fun measured(node: SemanticsNode): Rect {
            val origin = node.positionInRoot
            return Rect(origin.x, origin.y, origin.x + node.size.width, origin.y + node.size.height)
        }
        fun inside(label: String, child: Rect, visible: Rect) {
            assertTrue("$label measured $child, visible $visible", child.width > 0 && child.height > 0 &&
                child.left >= visible.left - 1 && child.top >= visible.top - 1 &&
                child.right <= visible.right + 1 && child.bottom <= visible.bottom + 1)
        }
        fun Rect.pixels() = org.json.JSONArray().put(left.toDouble()).put(top.toDouble())
            .put(right.toDouble()).put(bottom.toDouble())
        try {
            for (scale in listOf(100, 200)) {
              for (staticMode in if (testModes) listOf(false, true) else listOf(oldMotion)) {
                rule.runOnUiThread { rule.activity.setContent {} }
                rule.waitForIdle()
                preferences.edit().putInt("textScale", scale).putBoolean("compactLayout", true).commit()
                if (testModes) preferences.edit().putBoolean("reduceMotion", staticMode).putBoolean("lowPower", false).commit()
                rule.runOnUiThread { rule.activity.setContent {
                    val model = ViewModelProvider(rule.activity)[AppModel::class.java]
                    FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
                } }
                rule.waitUntil(10_000) { rule.activity.hasWindowFocus() }
                // A tablet may still be in touch mode after the previous test. Enter the
                // same keyboard input mode a real remote event establishes before focusing.
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                    .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
                rule.waitForIdle()
                val content = rule.onNodeWithTag("settings-content")
                val inDialog = hasAnyAncestor(isDialog())
                fun row(name: String) = hasText(name) and hasClickAction() and hasAnyAncestor(hasTestTag("settings-content"))
                fun option(label: String) = hasText(label) and hasClickAction() and inDialog
                fun awaitFocus(matcher: SemanticsMatcher) {
                    rule.waitUntil(5_000) { rule.onAllNodes(matcher and isFocused()).fetchSemanticsNodes().isNotEmpty() }
                }
                fun capture(root: SemanticsNodeInteraction, name: String) {
                    val bitmap = root.captureToImage().asAndroidBitmap()
                    File(rule.activity.filesDir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
                val sizeOptions = listOf("100%", "125%", "150%", "175%", "200%")
                val insetOptions = listOf("关闭", "16dp", "32dp", "48dp")
                val motionOptions = listOf("跟随系统", "减少动态")
                val safe = preferences.getInt("safeInset", 0)
                val initial = mapOf("字号" to "$scale%", "安全边距" to (if (safe == 0) "关闭" else "${safe}dp"),
                    "动效" to (if (preferences.getBoolean("reduceMotion", false)) "减少动态" else "跟随系统"))
                for ((name, labels) in listOf("字号" to sizeOptions, "安全边距" to insetOptions, "动效" to motionOptions)) {
                    content.performScrollToNode(hasText(name) and hasClickAction())
                    val trigger = rule.onNode(row(name))
                    trigger.performSemanticsAction(SemanticsActions.RequestFocus)
                    awaitFocus(row(name))
                    trigger.assert(hasText(initial.getValue(name)))
                    if (name == "字号") {
                        val root = rule.onRoot()
                        val filename = "appearance-summary-$scale.png"
                        capture(root, filename)
                        val screen = root.fetchSemanticsNode().boundsInRoot
                        val viewport = content.fetchSemanticsNode()
                        val visible = viewport.boundsInRoot.intersect(screen)
                        val nodes = initial.keys.associateWith { rule.onAllNodes(row(it)).fetchSemanticsNodes().singleOrNull() }
                        val geometry = org.json.JSONObject()
                        nodes.forEach { (key, node) -> if (node != null) geometry.put(key, measured(node).pixels()) }
                        summaryGeometry.put(org.json.JSONObject().put("file", filename).put("textScale", scale)
                            .put("season", DisplaySettingsStore.read(rule.activity).season.id).put("safeInsetDp", safe)
                            .put("reduceMotion", staticMode).put("scroll", viewport.config[SemanticsProperties.VerticalScrollAxisRange].value().toDouble())
                            .put("focus", name).put("screenPx", screen.pixels()).put("viewportPx", measured(viewport).pixels())
                            .put("visibleViewportPx", visible.pixels()).put("rowBoundsPx", geometry))
                        File(rule.activity.filesDir, "appearance-summary-geometry.json").writeText(summaryGeometry.toString(2))
                        inside("Settings viewport at $scale%", measured(viewport), visible)
                        if (scale == 100) {
                            val controls = nodes.map { (key, item) ->
                                val node = requireNotNull(item) { "Summary row $key is absent at $scale%, viewport $visible" }
                                measured(node).also { inside("Summary row $key", it, visible.intersect(node.boundsInRoot)) }
                            }
                            assertTrue("Summary rows are not aligned in reading order: $controls", controls.zipWithNext().all { (a,b) ->
                                kotlin.math.abs(a.left - b.left) <= 1 && kotlin.math.abs(a.right - b.right) <= 1 && a.bottom <= b.top + 1
                            })
                        }
                    }
                    val focusedRow = trigger.fetchSemanticsNode()
                    inside("Focused summary row $name at $scale%", measured(focusedRow),
                        content.fetchSemanticsNode().boundsInRoot.intersect(focusedRow.boundsInRoot))
                    trigger.performKeyInput { pressKey(Key.DirectionCenter) }
                    awaitFocus(option(initial.getValue(name)))
                    rule.onNode(option(initial.getValue(name))).assertIsSelected()
                    val list = rule.onNode(inDialog and SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
                    fun visible(label: String) {
                        val item = rule.onNode(option(label)).assertIsFocused().assertIsDisplayed().fetchSemanticsNode()
                        val viewport = list.fetchSemanticsNode().boundsInRoot
                        inside("Focused option $scale/$name/$label", measured(item), viewport.intersect(item.boundsInRoot))
                    }
                    if (scale == 200 && name == "字号") capture(rule.onNode(isDialog()), "appearance-picker-200.png")
                    list.performScrollToNode(hasText(labels.first()))
                    rule.onNode(option(labels.first())).performSemanticsAction(SemanticsActions.RequestFocus)
                    visible(labels.first())
                    labels.zipWithNext().forEach { (from,to) ->
                        rule.onNode(option(from)).performKeyInput { pressKey(Key.DirectionDown) }; visible(to)
                    }
                    labels.reversed().zipWithNext().forEach { (from,to) ->
                        rule.onNode(option(from)).performKeyInput { pressKey(Key.DirectionUp) }; visible(to)
                    }
                    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    awaitFocus(row(name))
                    trigger.assert(hasText(initial.getValue(name)))
                    proof.put(org.json.JSONObject().put("scale", scale).put("setting", name)
                        .put("buttons", labels.size).put("bidirectional", true).put("restored", true))
                }
                val homeLabels = listOf("来源快捷入口：" + if (home.getBoolean("showSources", true)) "显示" else "隐藏",
                    "常用频道：" + if (home.getBoolean("showChannels", true)) "显示" else "隐藏",
                    "继续观看：" + if (home.getBoolean("showHistory", true)) "显示" else "隐藏")
                content.performScrollToNode(hasText(homeLabels.first()))
                rule.onNodeWithText(homeLabels.first()).performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus)
                homeLabels.zipWithNext().forEach { (from,to) ->
                    rule.onNodeWithText(from).performKeyInput { pressKey(Key.DirectionRight) }
                    rule.onNodeWithText(to).assertIsDisplayed().assertIsFocused()
                }
                homeLabels.reversed().zipWithNext().forEach { (from,to) ->
                    rule.onNodeWithText(from).performKeyInput { pressKey(Key.DirectionLeft) }
                    rule.onNodeWithText(to).assertIsDisplayed().assertIsFocused()
                }
                proof.put(org.json.JSONObject().put("scale", scale).put("setting", "首页行显示").put("bidirectional", true))
              }
            }
            java.io.File(rule.activity.filesDir, "settings-rows-752.json").writeText(org.json.JSONObject()
                .put("status", "passed").put("rows", proof).put("externalNetwork", false)
                .put("scope", "Display pickers: vertical remote navigation and Back; home row: horizontal navigation").toString(2))
        } finally {
            rule.runOnUiThread { rule.activity.setContent {} }
            val restore = preferences.edit()
            if (hadScale) restore.putInt("textScale", oldScale) else restore.remove("textScale")
            if (hadCompact) restore.putBoolean("compactLayout", oldCompact) else restore.remove("compactLayout")
            if (testModes) {
                if (hadMotion) restore.putBoolean("reduceMotion", oldMotion) else restore.remove("reduceMotion")
                if (hadLowPower) restore.putBoolean("lowPower", oldLowPower) else restore.remove("lowPower")
            }
            restore.commit()
        }
    }

    @Test fun allSettingsCategoriesRemainReachableAtNormalAndLargeText() {
        val preferences = rule.activity.getSharedPreferences("display", 0)
        val oldScale = preferences.getInt("textScale", 100)
        val hadScale = preferences.contains("textScale")
        val names = listOf("外观", "播放", "音乐", "网络", "来源与运行时", "存储", "更新", "诊断", "关于")
        val proof = org.json.JSONArray()
        fun category(name: String) = rule.onNode(hasText(name) and hasAnyAncestor(hasTestTag("settings-categories")))
        try {
            for (scale in listOf(100, 200)) {
                rule.runOnUiThread { rule.activity.setContent {} }
                rule.waitForIdle()
                assertTrue(preferences.edit().putInt("textScale", scale).commit())
                rule.runOnUiThread { rule.activity.setContent {
                    val model = ViewModelProvider(rule.activity)[AppModel::class.java]
                    FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
                } }
                rule.waitUntil(10_000) { rule.activity.hasWindowFocus() }
                androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                    .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
                val first = category(names[0])
                val second = category(names[1])
                val firstBounds = first.fetchSemanticsNode().boundsInRoot
                val firstCenter = firstBounds.center
                val secondCenter = second.fetchSemanticsNode().boundsInRoot.center
                val horizontal = kotlin.math.abs(secondCenter.x - firstCenter.x) > kotlin.math.abs(secondCenter.y - firstCenter.y)
                val forward = if (horizontal) Key.DirectionRight else Key.DirectionDown
                val backward = if (horizontal) Key.DirectionLeft else Key.DirectionUp
                val checkedIcons = mutableSetOf<String>()
                fun focus(label: String) {
                    try {
                        val bounds = category(label).assertIsFocused().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                        if (!horizontal) {
                            assertEquals("Left edge of $label", firstBounds.left, bounds.left, 1f)
                            assertEquals("Right edge of $label", firstBounds.right, bounds.right, 1f)
                        }
                        if (label in listOf("外观", "来源与运行时", "存储", "更新") && label !in checkedIcons) {
                            val textLeft = rule.onNode(hasText(label) and hasAnyAncestor(hasTestTag("settings-categories")),
                                useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
                            val image = category(label).captureToImage().asAndroidBitmap()
                            val right = (textLeft - bounds.left).toInt() - 2
                            val left = maxOf(8, right - image.height * 3 / 4)
                            val colors = TvSeason.entries.flatMap { listOf(it.palette.background.toArgb(), it.palette.accent.toArgb()) }.toSet()
                            var stroke = 0
                            for (x in left until right.coerceAtMost(image.width)) for (y in image.height / 4 until 3 * image.height / 4) {
                                if (image.getPixel(x, y) in colors) stroke++
                            }
                            assertTrue("Missing icon before $label at $scale%", stroke >= 8)
                            checkedIcons += label
                        }
                    }
                    catch (failure: AssertionError) {
                        val focused = rule.onAllNodes(isFocused()).fetchSemanticsNodes().map { it.config.toString() }
                        throw AssertionError("Settings focus $scale% horizontal=$horizontal expected $label, found $focused", failure)
                    }
                }
                first.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
                focus(names.first())
                names.zipWithNext().forEach { (from, to) ->
                    category(from).performKeyInput { pressKey(forward) }
                    focus(to)
                }
                category(names.last()).performKeyInput { pressKey(Key.DirectionCenter) }
                category(names.last()).assertIsSelected()
                rule.onNodeWithText("原生 Android TV 应用", substring = true).assertIsDisplayed()
                names.asReversed().zipWithNext().forEach { (from, to) ->
                    category(from).performKeyInput { pressKey(backward) }
                    focus(to)
                }
                first.performKeyInput { pressKey(Key.DirectionCenter) }
                first.assertIsSelected()
                proof.put(org.json.JSONObject().put("textScale", scale).put("horizontal", horizontal)
                    .put("categories", names.size).put("bidirectional", true).put("fullWidthRows", !horizontal)
                    .put("updatedIconsVerified", checkedIcons.size))
            }
            rule.activity.filesDir.resolve("settings-categories-120.json").writeText(proof.toString(2))
        } finally {
            rule.runOnUiThread { rule.activity.setContent {} }
            val edit = preferences.edit()
            if (hadScale) edit.putInt("textScale", oldScale) else edit.remove("textScale")
            edit.commit()
        }
    }
}
