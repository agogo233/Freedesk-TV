package com.freedesk.tv

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import com.freedesk.tv.youtube.YouTubeAccountStore
import com.freedesk.tv.youtube.YouTubeClient
import com.freedesk.tv.youtube.YouTubeItem
import com.freedesk.tv.youtube.YouTubeModuleSettings
import com.freedesk.tv.youtube.YouTubeRouteState
import com.freedesk.tv.youtube.YouTubeSettings
import com.freedesk.tv.youtube.TvChannelPreference
import com.freedesk.tv.youtube.youtubeAccountStorage
import com.freedesk.tv.youtube.youtubeAccountTokenKey
import com.freedesk.tv.youtube.youtubeOAuthClientFingerprint
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class TvUiExperienceDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun homeStartsStillAndNavigationKeepsItsSlide() {
        val activity = rule.activity
        val settings = activity.getSharedPreferences("display", 0)
        val oldMotion = settings.getBoolean("reduceMotion", false)
        val oldLowPower = settings.getBoolean("lowPower", false)
        val hadMotion = settings.contains("reduceMotion")
        val hadLowPower = settings.contains("lowPower")
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        var page by mutableStateOf("首页")
        try {
            rule.mainClock.autoAdvance = false
            rule.runOnUiThread {
                settings.edit().putBoolean("reduceMotion", false).putBoolean("lowPower", false).commit()
                val model = ViewModelProvider(activity)[AppModel::class.java]
                activity.setContent { FreedeskApp(AppState(page = page), model, null, {}, {}, {}, {}, 0) }
            }
            fun left(tag: String): Float = rule.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.x
            rule.mainClock.advanceTimeBy(48)
            val firstHome = left("home-content")
            rule.mainClock.advanceTimeBy(320)
            assertEquals("Initial Home should already be at rest", firstHome, left("home-content"), 0.5f)

            rule.runOnUiThread { page = "设置" }
            rule.mainClock.advanceTimeBy(48)
            val slidingSettings = left("settings-content")
            rule.mainClock.advanceTimeBy(320)
            assertTrue("Navigation should slide in from the right", slidingSettings > left("settings-content"))
        } finally {
            rule.mainClock.autoAdvance = true
            rule.runOnUiThread {
                settings.edit().apply {
                    if (hadMotion) putBoolean("reduceMotion", oldMotion) else remove("reduceMotion")
                    if (hadLowPower) putBoolean("lowPower", oldLowPower) else remove("lowPower")
                }.commit()
            }
        }
    }

    @Test fun youtubePlaybackSettingsWaitForCommitAndKeepChannelEditsOrdered() {
        val context = rule.activity.applicationContext
        val name = "owned-playback-settings-${UUID.randomUUID()}"
        val raw = context.getSharedPreferences(name, 0)
        val other = YouTubeSettings(context, name)
        val channel = "UC" + "a".repeat(22)
        val otherChannel = "UC" + "b".repeat(22)
        data class WriteGate(val key: String, val entered: CountDownLatch = CountDownLatch(1),
            val release: CountDownLatch = CountDownLatch(1))
        val hdr = WriteGate("hdmiHdrCompatibilityEnabled")
        val channels = WriteGate("channelPlayback")
        val gate = AtomicReference<WriteGate?>()
        val mainWrites = AtomicInteger()
        val blockedWrites = AtomicInteger()
        val slow = object : ContextWrapper(context) {
            override fun getSharedPreferences(file: String, mode: Int): SharedPreferences {
                val prefs = super.getSharedPreferences(file, mode)
                return object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = prefs.edit()
                        return object : SharedPreferences.Editor by editor {
                            private var modified = ""
                            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                                modified = key
                                editor.putBoolean(key, value)
                                return this
                            }
                            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                                modified = key
                                editor.putString(key, value)
                                return this
                            }
                            override fun commit(): Boolean {
                                if (Looper.myLooper() == Looper.getMainLooper()) mainWrites.incrementAndGet()
                                val delayed = gate.get()?.takeIf { it.key == modified && gate.compareAndSet(it, null) }
                                val result = editor.commit()
                                if (delayed == null) return result
                                assertTrue(result)
                                blockedWrites.incrementAndGet()
                                delayed.entered.countDown()
                                check(delayed.release.await(8, TimeUnit.SECONDS))
                                return false
                            }
                        }
                    }
                }
            }
        }
        val settings = YouTubeSettings(slow, name)
        val pending = "正在保存本机资料…"
        val failed = "本机资料保存失败，请重试"
        val heartbeatMs = mutableListOf<Long>()
        fun show(channelId: String = "") = rule.runOnUiThread {
            rule.activity.setContent {
                androidx.tv.material3.MaterialTheme {
                    key(channelId) { YouTubeModuleSettings(settings, close = {}, channelId = channelId) }
                }
            }
        }
        fun visible(label: String) = rule.waitUntil(10000) { rule.onNodeWithText(label).isDisplayed() }
        fun click(label: String) { visible(label); rule.onNodeWithText(label).performClick() }
        fun checkResponsive(duringWrite: WriteGate, label: String, checkState: () -> Unit) {
            assertTrue(duringWrite.entered.await(3, TimeUnit.SECONDS))
            val start = SystemClock.elapsedRealtime()
            val heartbeat = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
            assertTrue(heartbeat.await(1500, TimeUnit.MILLISECONDS))
            heartbeatMs += SystemClock.elapsedRealtime() - start
            visible(pending)
            click(label)
            checkState()
            SystemClock.sleep((750 - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
            duringWrite.release.countDown()
            visible(failed)
        }
        try {
            show()
            click("播放与画面")
            gate.set(hdr)
            click("HDMI HDR兼容：关闭")
            checkResponsive(hdr, "HDMI HDR兼容：关闭") {
                assertTrue(raw.getBoolean(hdr.key, false))
                assertFalse(other.hdmiHdrCompatibilityEnabled())
            }
            assertFalse(raw.contains(hdr.key))
            click("HDMI HDR兼容：关闭")
            visible("HDMI HDR兼容：开启")
            assertTrue(other.hdmiHdrCompatibilityEnabled())

            val previous = TvChannelPreference(speed = 1f, languages = listOf("en"))
            other.saveChannelPreference(channel, previous)
            show(channel)
            gate.set(channels)
            click("本频道倍速：1.0×")
            val ordered = mutableListOf<CompletableFuture<*>>()
            checkResponsive(channels, "本频道倍速：1.0×") {
                assertTrue(raw.getString(channels.key, "").orEmpty().contains("1.25"))
                assertEquals(previous, other.channelPreference(channel))
                ordered += other.enqueueChannelPreference(otherChannel) { TvChannelPreference(speed = .75f) }
                ordered += other.enqueueClearChannelPreferences()
                ordered += other.enqueueChannelPreference(channel) { it.copy(captions = false) }
                ordered += settings.enqueueChannelPreference(channel) { it.copy(languages = listOf("zh")) }
                assertTrue(ordered.none { it.isDone })
            }
            ordered.forEach { it.get(3, TimeUnit.SECONDS) }
            assertEquals(TvChannelPreference(captions = false, languages = listOf("zh")), other.channelPreference(channel))
            assertEquals(TvChannelPreference(), other.channelPreference(otherChannel))
            assertEquals(2, blockedWrites.get())
            assertEquals(0, mainWrites.get())
            File(context.filesDir, "youtube-settings-slow-io.json").writeText(JSONObject()
                .put("minimumHoldMs", 750).put("mainHeartbeatMs", org.json.JSONArray(heartbeatMs))
                .put("blockedWrites", blockedWrites.get()).put("mainThreadWrites", mainWrites.get())
                .put("unconfirmedValuesHidden", true).put("hdrRollbackAndRetry", true)
                .put("channelWriteClearAndNewEditOrdered", true).toString(2))
        } finally {
            hdr.release.countDown()
            channels.release.countDown()
            rule.runOnUiThread { rule.activity.setContent {} }
            YouTubeSettings.clearProfile(context, name)
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun youtubeLogoutKeepsUiResponsiveRollsBackFailureAndRetries() {
        val context = rule.activity.applicationContext
        val name = "owned-logout-${UUID.randomUUID()}"
        val realStore = YouTubeAccountStore(context, name)
        val first = realStore.addAccount("自有退出档案")
        val second = realStore.addAccount("自有保留档案")
        val firstRoute = YouTubeSettings(context, youtubeAccountStorage(first))
        val secondRoute = YouTubeSettings(context, youtubeAccountStorage(second))
        val sample = YouTubeItem("abcdefghijk", "自有待播")
        val tokenKey = youtubeAccountTokenKey(first)
        val entered = List(2) { CountDownLatch(1) }
        val release = List(2) { CountDownLatch(1) }
        val attempts = AtomicInteger()
        val mainWrites = AtomicInteger()
        val slowContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(file: String, mode: Int): SharedPreferences {
                val prefs = super.getSharedPreferences(file, mode)
                return object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val delegate = prefs.edit()
                        return object : SharedPreferences.Editor by delegate {
                            private var removesGrant = false
                            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                                delegate.putLong(key, value)
                                return this
                            }
                            override fun remove(key: String): SharedPreferences.Editor {
                                removesGrant = removesGrant || key == tokenKey
                                delegate.remove(key)
                                return this
                            }
                            override fun commit(): Boolean {
                                if (!removesGrant) return delegate.commit()
                                val attempt = attempts.getAndIncrement()
                                if (Looper.myLooper() == Looper.getMainLooper()) mainWrites.incrementAndGet()
                                entered[attempt].countDown()
                                check(release[attempt].await(6, TimeUnit.SECONDS))
                                // Exercise Android's failure shape: memory shows the edit before the disk result.
                                return delegate.commit() && attempt != 0
                            }
                        }
                    }
                }
            }
        }
        try {
            realStore.configure("owned-client-123456.apps.googleusercontent.com", "owned-test-secret")
            realStore.selectAccount(second)
            realStore.save("tokens", JSONObject().put("access_token", "owned-second"))
            realStore.selectAccount(first)
            realStore.save("tokens", JSONObject().put("access_token", "owned-first"))
            val initialRevision = realStore.revision()
            val fingerprint = youtubeOAuthClientFingerprint(checkNotNull(realStore.clientConfiguration()))
            assertTrue(firstRoute.saveRoute(YouTubeRouteState(section = "搜索", query = "自有甲目录")))
            assertTrue(secondRoute.saveRoute(YouTubeRouteState(section = "搜索", query = "自有乙目录")))
            firstRoute.saveLastVideo(sample.id)
            firstRoute.saveQueue(listOf(sample), true)
            val store = YouTubeAccountStore(slowContext, name)
            rule.runOnUiThread {
                rule.activity.setContent {
                    androidx.tv.material3.MaterialTheme {
                        YouTubeClient(store, accountEntry = true, accountChanged = {}, exit = {})
                    }
                }
            }
            val logout = rule.onNodeWithText("退出账号")
            val signed = rule.onNodeWithText("本机已保存 Google 授权")
            rule.waitUntil(10000) { logout.isDisplayed() }
            var lateRefresh: CompletableFuture<IllegalArgumentException>? = null
            val heartbeatMs = (0..1).map { attempt ->
                logout.performClick()
                assertTrue(entered[attempt].await(3, TimeUnit.SECONDS))
                val start = SystemClock.elapsedRealtime()
                val heartbeat = CountDownLatch(1)
                Handler(Looper.getMainLooper()).post { heartbeat.countDown() }
                assertTrue("The main thread must respond before the blocked disk write is released",
                    heartbeat.await(1500, TimeUnit.MILLISECONDS))
                val elapsed = SystemClock.elapsedRealtime() - start
                rule.onNodeWithText("正在退出账号…").assertIsDisplayed()
                signed.assertIsDisplayed()
                logout.assertIsNotEnabled()
                assertTrue(firstRoute.hasRoute())
                if (attempt == 0) {
                    val started = CountDownLatch(1)
                    lateRefresh = CompletableFuture.supplyAsync {
                        val competingStore = YouTubeAccountStore(context, name)
                        started.countDown()
                        assertThrows(IllegalArgumentException::class.java) {
                            competingStore.saveTokensForClient(fingerprint, initialRevision, JSONObject().put("access_token", "late-refresh"))
                        }
                    }
                    assertTrue(started.await(2, TimeUnit.SECONDS))
                }
                SystemClock.sleep((750 - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
                if (attempt == 0) assertFalse(checkNotNull(lateRefresh).isDone)
                release[attempt].countDown()
                val result = if (attempt == 0) "本机授权保存失败，请重试退出" else "已清除本机授权"
                rule.waitUntil(10000) { rule.onNodeWithText(result).isDisplayed() }
                if (attempt == 0) {
                    assertEquals("owned-first", realStore.authorization(first)?.getString("access_token"))
                    assertTrue(firstRoute.hasRoute())
                    assertEquals(sample.id, firstRoute.lastVideo())
                    logout.assertIsEnabled()
                    checkNotNull(lateRefresh).get(3, TimeUnit.SECONDS)
                }
                elapsed
            }
            assertEquals(0, mainWrites.get())
            assertFalse(realStore.hasAuthorization(first))
            assertFalse(firstRoute.hasRoute())
            assertEquals("", firstRoute.lastVideo())
            assertEquals(listOf(sample.id), firstRoute.queue().map { it.id })
            assertEquals("owned-second", realStore.authorization(second)?.getString("access_token"))
            assertEquals("自有乙目录", secondRoute.route().query)
            File(context.filesDir, "youtube-logout-local.json").writeText(JSONObject().put("pendingAttempts", attempts.get())
                .put("mainThreadWrites", mainWrites.get()).put("minimumHoldMs", 750)
                .put("mainHeartbeatMs", org.json.JSONArray(heartbeatMs)).put("rollbackAndRetry", true)
                .put("concurrentRefreshRejected", true).put("otherAccountPreserved", true).toString(2))
        } finally {
            release.forEach { it.countDown() }
            rule.runOnUiThread { rule.activity.setContent {} }
            context.deleteSharedPreferences(name)
            for (id in listOf(first, second)) YouTubeSettings.clearProfile(context, youtubeAccountStorage(id))
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("freedesk-$name") }
        }
    }

    @Test fun playbackHeadingKeepsTimeAndFormatVisibleAtDoubleText() {
        val title = "原创电影验收样本与完整片名".repeat(8)
        var large by mutableStateOf(false)
        rule.runOnUiThread {
            rule.activity.setContent {
                TvDisplayTheme(TvDisplaySettings(textScale = if (large) 200 else 100, reduceMotion = true)) {
                    Box(Modifier.width(if (large) 440.dp else 700.dp)) {
                        PlayerHeading(title, "3840×2160 · HDR", 42_000, 5_400_000)
                    }
                }
            }
        }
        val titleNode = rule.onNodeWithText(title)
        val format = rule.onNodeWithText("3840×2160 · HDR")
        val time = rule.onNodeWithText("${timeLabel(42_000)} / ${timeLabel(5_400_000)}")
        fun bounds(node: SemanticsNodeInteraction) = node.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(bounds(titleNode).right < bounds(format).left && bounds(format).right < bounds(time).left)
        rule.runOnIdle { large = true }
        assertTrue(bounds(titleNode).bottom <= bounds(format).top)
        assertTrue(bounds(titleNode).bottom <= bounds(time).top)
        for (node in listOf(format, time)) {
            val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layout)) }
            assertTrue(layout.none { it.hasVisualOverflow })
        }
    }

    @Test fun largeVodDetailKeepsPlaybackReachableAndReadsLongOverviewWithRemote() {
        val activity = rule.activity
        val inst = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val title = "从森林到远海的原创影视验收超长片名".repeat(5)
        val description = "这是用于验证大字号和遥控滚动的离线影视简介。".repeat(85)
        val source = Source("owned-detail-ui", "原创长名称来源".repeat(8), "", 1)
        val episodes = (1..23).map { Episode("第${it}集", "http://127.0.0.1:9/$it.mp4") }
        val movie = Media("owned-detail-ui", source.id, "1", title, summary = description,
            lines = listOf(PlayLine("第一线路", episodes)))
        val shortMovie = movie.copy(id = "owned-title-ui", summary = "")
        val selected = mutableStateOf(movie)
        rule.runOnUiThread {
            val model = ViewModelProvider(activity)[AppModel::class.java]
            activity.setContent {
                val pixels = activity.resources.displayMetrics
                val density = pixels.heightPixels / 540f
                val config = android.content.res.Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = (pixels.widthPixels / density).toInt()
                    screenHeightDp = 540
                    uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                        android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 2f)) {
                    FreedeskApp(AppState(page = "影视", detail = selected.value, sources = listOf(source)),
                        model, null, {}, {}, {}, {}, 0)
                }
            }
        }
        inst.setInTouchMode(false)
        val play = rule.onNodeWithText("播放")
        play.assertIsDisplayed().assertIsFocused()
        val wordmark = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        rule.onNodeWithText("YouTube", useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(wordmark)) }
        assertEquals(1, wordmark.single().lineCount)
        assertFalse(wordmark.single().hasVisualOverflow)
        val overview = rule.onNodeWithText("展开简介")
        overview.performScrollTo().performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        overview.performKeyInput { pressKey(Key.DirectionCenter) }
        rule.onNodeWithText("影视简介").assertIsDisplayed()
        val reading = rule.onNode(hasScrollAction() and isFocused())
        fun offset() = reading.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val start = offset()
        reading.performKeyInput { pressKey(Key.DirectionDown); pressKey(Key.DirectionDown) }
        assertTrue(offset() > start)
        rule.onNodeWithText("关闭").assertIsDisplayed()
        inst.uiAutomation.takeScreenshot()?.let { bitmap ->
            File(activity.filesDir, "vod-detail-large-summary.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        overview.assertIsFocused()
        rule.onNodeWithText("影视简介").assertDoesNotExist()
        rule.runOnUiThread { selected.value = shortMovie }
        play.assertIsFocused()
        rule.onNodeWithText("完整片名").performScrollTo().performClick()
        rule.onNode(hasText(title) and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }
    @Test fun resumingOnlyReloadsPersonalDataAfterACommit() {
        val scenario = rule.activityRule.scenario
        val app = rule.activity.application as FreedeskApplication
        val store = app.library
        val id = "resume-history-${java.util.UUID.randomUUID()}"
        val media = Media(id, "local", id, "Owned resume history")
        val generation = AppModel::class.java.getDeclaredField("personalGeneration").apply { isAccessible = true }
        lateinit var model: AppModel
        rule.runOnIdle {
            model = ViewModelProvider(rule.activity)[AppModel::class.java]
            assertEquals("Startup and first resume share one refresh", 1L, generation.getLong(model))
        }
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        rule.runOnIdle {
            assertEquals("Unchanged data is reused when the activity returns", 1L, generation.getLong(model))
        }
        try {
            scenario.moveToState(Lifecycle.State.CREATED)
            store.saveHistory(media, "Owned episode", 12_000, 60_000)
            scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(5_000) {
                model.state.value.history.any { it.media.id == media.id && it.position == 12_000L }
            }
            rule.runOnIdle {
                assertEquals("A committed history entry invalidates the cached data", 2L, generation.getLong(model))
            }
        } finally {
            store.deleteHistory(media.id)
        }
    }

    @Test fun visiblePersonalPagesApplyCommittedHistoryAndFavoritesWithoutUnchangedReloads() {
        val store = (rule.activity.application as FreedeskApplication).library
        val model = rule.runOnIdle { ViewModelProvider(rule.activity)[AppModel::class.java] }
        val id = "owned-personal-${java.util.UUID.randomUUID()}"
        val movie = Media(id, "local", id, "自有迟到的播放记录")
        val saved = movie.copy(id = "$id-favorite", title = "自有实测收藏")
        val personal = AppModel::class.java.getDeclaredField("personalGeneration").apply { isAccessible = true }
        val sources = AppModel::class.java.getDeclaredField("libraryGeneration").apply { isAccessible = true }
        val sourceReads = rule.runOnIdle { sources.getLong(model) }
        try {
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            store.saveHistory(movie, "原进度", 16_000, 90_000)
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(10_000) { model.state.value.history.any { it.media.id == id && it.position == 16_000L } }
            rule.onNodeWithText("继续上次播放 · 原进度").assertIsDisplayed()
            val beforeCommit = rule.runOnIdle { personal.getLong(model) }
            store.saveHistory(movie, "写入后的进度", 42_000, 90_000)
            rule.waitUntil(10_000) { model.state.value.history.any { it.media.id == id && it.position == 42_000L } }
            rule.onNodeWithText("继续上次播放 · 写入后的进度").assertIsDisplayed()
            rule.runOnIdle { assertEquals(beforeCommit + 1, personal.getLong(model)); model.page("我的") }
            rule.onNodeWithText("收藏").performClick()
            val beforeFavorite = rule.runOnIdle { personal.getLong(model).also { model.favorite(saved) } }
            rule.waitUntil(10_000) { model.state.value.favorites.any { it.id == saved.id } }
            rule.onNodeWithContentDescription(saved.title).assertIsDisplayed()
            val beforeNavigation = rule.runOnIdle { personal.getLong(model) }
            assertEquals(beforeFavorite + 1, beforeNavigation)
            repeat(10) {
                rule.runOnIdle { model.page("设置") }
                rule.runOnIdle { model.page("首页") }
            }
            rule.runOnIdle {
                assertEquals(beforeNavigation, personal.getLong(model))
                assertEquals(sourceReads, sources.getLong(model))
                model.page("设置")
            }
            rule.waitForIdle()
            store.saveHistory(movie, "设置页期间的进度", 58_000, 90_000)
            rule.runOnIdle {
                assertEquals(beforeNavigation, personal.getLong(model))
                model.page("首页")
            }
            rule.waitUntil(10_000) { model.state.value.history.any { it.media.id == id && it.position == 58_000L } }
            rule.onNodeWithText("继续上次播放 · 设置页期间的进度").assertIsDisplayed()
        } finally {
            store.deleteHistory(movie.id)
            store.favorite(saved, false)
        }
    }

    @Test fun committingAnImportReloadsSourcesOnceAndRetainsPersonalData() {
        val app = rule.activity.application as FreedeskApplication
        val model = rule.runOnIdle { ViewModelProvider(rule.activity)[AppModel::class.java] }
        val store = app.library
        val prefs = app.getSharedPreferences("repository-scope", 0)
        val previousOrigin = prefs.getString("origin", null)
        val previousEnabled = prefs.getStringSet("enabled_origins", null)?.toSet()
        val fields = listOf("libraryGeneration", "personalGeneration", "musicGeneration").map { name ->
            AppModel::class.java.getDeclaredField(name).apply { isAccessible = true }
        }
        val id = "owned-import-${java.util.UUID.randomUUID()}"
        val movie = Media(id, "local", id, "自有保留记录")
        OwnedMediaHttpServer { request ->
            if (request.path == "/$id.json") OwnedMediaHttpServer.Reply(
                """{"sites":[{"key":"owned","name":"自有导入站点","type":1,"api":"https://example.invalid/owned"}]}""".toByteArray())
            else OwnedMediaHttpServer.Reply(byteArrayOf(), 404)
        }.use { server ->
            val origin = "${server.url}/$id.json"
            try {
                rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                store.saveHistory(movie, "保留", 28_000, 90_000)
                rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                rule.waitUntil(10_000) { model.state.value.history.any { it.media.id == id } }
                rule.runOnIdle { model.page("来源"); model.importUrl(origin) }
                rule.waitUntil(10_000) { model.state.value.importPreview?.origin == origin && !model.state.value.busy }
                val before = rule.runOnIdle { fields.map { it.getLong(model) }.also { model.confirmImport() } }
                rule.waitUntil(10_000) {
                    val state = model.state.value
                    !state.busy && state.importPreview == null && state.revisions[origin] == 1 &&
                        state.sources.any { it.origin == origin && it.siteKey == "owned" }
                }
                rule.runOnIdle {
                    assertEquals(listOf(before[0] + 1, before[1], before[2]), fields.map { it.getLong(model) })
                    assertEquals(28_000L, model.state.value.history.single { it.media.id == id }.position)
                    assertEquals(origin, model.state.value.activeRepository)
                }
                assertEquals(listOf("/$id.json"), server.requests.map { it.path })
            } finally {
                store.previewRepositoryDeletion(origin)?.let(store::deleteRepository)
                prefs.edit().putString("origin", previousOrigin).putStringSet("enabled_origins", previousEnabled).commit()
                store.deleteHistory(id)
            }
        }
    }

    @Test fun visibleBatchRemovalPublishesOnlyOneRefreshPerOperation() {
        val store = (rule.activity.application as FreedeskApplication).library
        val model = rule.runOnIdle { ViewModelProvider(rule.activity)[AppModel::class.java] }
        val id = "owned-personal-batch-${java.util.UUID.randomUUID()}"
        val selected = List(120) { index -> Media("$id-$index", "local", "$index", "自有批次 $index") }
        val retained = Media("$id-retained", "local", id, "自有保留项")
        val ids = selected.map { it.id }.toSet()
        val generation = AppModel::class.java.getDeclaredField("personalGeneration").apply { isAccessible = true }
        fun counters(favorites: Boolean) = rule.runOnIdle {
            val version = store.personalDataChanges.value
            listOf(if (favorites) version.favorites else version.history, generation.getLong(model))
        }
        fun remove(favorites: Boolean): List<Long> {
            val before = counters(favorites)
            rule.runOnIdle { if (favorites) model.removeFavorites(selected) else model.removeHistory(selected) }
            rule.waitUntil(20_000) {
                if (favorites) model.state.value.favorites.none { it.id in ids }
                else model.state.value.history.none { it.media.id in ids }
            }
            return counters(favorites).zip(before) { after, initial -> after - initial }
        }
        try {
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            (selected + retained).forEach { media ->
                store.favorite(media, true)
                store.saveHistory(media, "第1集", 12_000, 80_000)
            }
            rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            rule.waitUntil(20_000) {
                model.state.value.favorites.count { it.id in ids } == 120 &&
                    model.state.value.history.count { it.media.id in ids } == 120
            }
            rule.runOnIdle { model.page("我的") }
            rule.onNodeWithText("收藏").performClick()
            val favoriteCounts = remove(favorites = true)
            rule.onNodeWithContentDescription(retained.title).assertIsDisplayed()
            rule.onNodeWithContentDescription(selected.last().title).assertDoesNotExist()
            assertEquals(120, model.state.value.history.count { it.media.id in ids })
            rule.onNodeWithText("历史").performClick()
            val historyCounts = remove(favorites = false)
            assertTrue(model.state.value.history.any { it.media.id == retained.id })
            assertEquals("Each batch of 120 removals publishes one revision and starts one read",
                listOf(listOf(1L, 1L), listOf(1L, 1L)), listOf(favoriteCounts, historyCounts))
        } finally {
            rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            (selected + retained).forEach { media -> store.favorite(media, false); store.deleteHistory(media.id) }
        }
    }

    @Test fun backEndsEditingWithoutLosingValueAndDoneLeavesEditor() {
        var value by mutableStateOf("原有地址")
        rule.runOnUiThread { rule.activity.setContent { TvDisplayTheme(TvDisplaySettings()) {
            Column { InputField(value, { value = it }, "输入地址"); TvAction("确认操作") {} }
        } } }
        rule.onNodeWithText("原有地址").performClick()
        rule.onNode(hasSetTextAction()).performTextReplacement("保留此内容")
        rule.onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Back) }
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        rule.onNodeWithText("保留此内容").assertExists()
        assertEquals("保留此内容", value)
        rule.onNodeWithText("保留此内容").performClick()
        rule.onNode(hasSetTextAction()).performImeAction()
        rule.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        rule.onNodeWithText("确认操作").assertIsFocused()
    }
    @Test fun themeCombinesSystemAndApplicationScale() {
        var observed: TvDisplaySettings? = null
        rule.runOnUiThread { rule.activity.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1.3f)) {
                TvDisplayTheme(TvDisplaySettings(textScale = 125)) { observed = LocalTvDisplay.current; TvAction("有效字号") {} }
            }
        } }
        rule.waitForIdle(); assertTrue(observed!!.largeText);assertEquals(1.625f, observed!!.effectiveFontScale, .001f)
    }
    @Test fun dialogClosesTwentyTimesAndRestoresTriggerFocus() {
        var open by mutableStateOf(false)
        val trigger = FocusRequester()
        rule.runOnUiThread { rule.activity.setContent { TvDisplayTheme(TvDisplaySettings(reduceMotion = true)) {
            TvAction("打开样本", Modifier.focusRequester(trigger)) { open = true }
            if (open) TvDialog({ open = false }) { TvAction("取消样本") { open = false } }
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard); withFrameNanos { }; trigger.requestFocus() }
        } } }
        repeat(20) {
            rule.onNodeWithText("打开样本").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
            rule.onNodeWithText("取消样本").assertIsFocused().performKeyInput { pressKey(Key.DirectionCenter) }
            rule.onNodeWithText("打开样本").assertIsFocused()
        }
    }
    @Test fun largeSettingsCanScrollToRecoveryAction() {
        rule.runOnUiThread { rule.activity.setContent {
            val model = ViewModelProvider(rule.activity)[AppModel::class.java]
            FreedeskApp(AppState(page = "设置"), model, null, {}, {}, {}, {}, 0)
        } }
        rule.onNodeWithTag("settings-content").performScrollToNode(hasText("字号"))
        rule.onNode(hasText("字号") and hasClickAction()).performClick()
        rule.onNode(hasAnyAncestor(isDialog()) and SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            .performScrollToNode(hasText("200%"))
        rule.onNode(hasAnyAncestor(isDialog()) and hasText("200%") and hasClickAction()).performClick()
        rule.onNodeWithTag("settings-content").performScrollToNode(hasText("恢复默认显示"))
        rule.onNodeWithText("恢复默认显示").assertIsDisplayed()
        rule.onRoot().captureToImage().asAndroidBitmap().let { bitmap ->
            File(rule.activity.filesDir, "v76-settings-200.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        rule.onNodeWithText("恢复默认显示").performClick()
    }
    @Test fun ownedHomeLibraryAndSourcesRenderWithoutExecutingSources() {
        val item = Media("owned-ui", "local", "owned-ui", "自有界面样本", vodYear = "2026", remark = "布局验证",
            lines = listOf(PlayLine("样本", listOf(Episode("第一集", "content://owned/ui")))))
        val source = Source("owned-source", "自有来源样本", "https://example.org/owned", 1, origin = "owned")
        var page by mutableStateOf("首页")
        rule.runOnUiThread { rule.activity.setContent {
            val model = ViewModelProvider(rule.activity)[AppModel::class.java]
            FreedeskApp(AppState(page = page, sources = listOf(source), activeRepository = "owned", favorites = listOf(item),
                history = listOf(History(item, "第一集", 30000, 120000, 1))), model, null, {}, {}, {}, {}, 0)
        } }
        for ((name, file) in listOf("首页" to "home", "我的" to "library", "来源" to "sources")) {
            rule.runOnUiThread { page = name }; rule.waitForIdle()
            if (name == "首页") rule.onNodeWithText("常用入口").assertIsDisplayed()
            rule.onRoot().captureToImage().asAndroidBitmap().let { bitmap ->
                File(rule.activity.filesDir, "v76-$file.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
        rule.onNodeWithText("自有来源样本").assertExists()
    }

    @Test fun homePosterRowFitsSafeAreaAndRestoresRemoteFocusAfterDetail() {
        val activity = rule.activity
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val fixtures = (1..12).map {
            Media("home-fit-$it", "local", "home-fit-$it", "续播样本 $it")
        }
        val history = fixtures.map { History(it, "第1集", 30000, 120000, 1) }
        val favorites = fixtures.map { it.copy(id = "favorite-${it.id}", title = "收藏 · ${it.title}") }
        var shownHistory by mutableStateOf(history)
        rule.runOnUiThread {
            activity.getSharedPreferences("display", 0).edit().putBoolean("compactLayout", true)
                .putBoolean("reduceMotion", true).putInt("textScale", 100).putInt("safeInset", 48).commit()
            activity.getSharedPreferences("home", 0).edit().putBoolean("showHistory", true).commit()
            val model = ViewModelProvider(activity)[AppModel::class.java]
            activity.setContent {
                val state by model.state.collectAsState()
                val density = activity.resources.displayMetrics.widthPixels / 1280f
                val config = android.content.res.Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = 1280
                    screenHeightDp = 720
                    uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                        android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 1f)) {
                    FreedeskApp(AppState(history = shownHistory, favorites = favorites, detail = state.detail),
                        model, null, {}, {}, {}, {}, 0)
                }
            }
        }
        instrumentation.setInTouchMode(false)
        val row = rule.onNodeWithTag("home-continue")
        val cards = rule.onAllNodes(hasContentDescription("续播样本 ", substring = true) and
            hasAnyAncestor(hasTestTag("home-continue")))
        val rowBounds = row.fetchSemanticsNode().boundsInRoot
        val visible = cards.fetchSemanticsNodes().filter { it.boundsInRoot.width > 0f }
        assertEquals(6, visible.size)
        assertTrue(visible.all { it.boundsInRoot.left >= rowBounds.left && it.boundsInRoot.right <= rowBounds.right })
        assertTrue(visible.map { it.boundsInRoot.width }.let { it.max() - it.min() <= 1f })
        rule.onRoot().captureToImage().asAndroidBitmap().let { bitmap ->
            File(activity.filesDir, "home-full-rows.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        val target = rule.onNodeWithContentDescription("续播样本 12 · 第1集 · 00:30")
        row.performScrollToIndex(11)
        target.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        target.performKeyInput { pressKey(Key.DirectionCenter) }
        rule.onNodeWithTag("home-continue").assertDoesNotExist()
        // Reorder the history while the row is detached. The old scroll position now shows another card.
        rule.runOnIdle { shownHistory = listOf(history.last()) + history.dropLast(1) }
        rule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        target.assertIsDisplayed().assertIsFocused()
        rule.onNodeWithTag("home-content").performScrollToNode(hasTestTag("home-favorites"))
        rule.onNodeWithTag("home-favorites").performScrollToIndex(11)
        val favorite = rule.onNodeWithContentDescription("收藏 · 续播样本 12")
        favorite.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        favorite.assertIsDisplayed().assertIsFocused()
        favorite.performKeyInput { pressKey(Key.DirectionCenter) }
        rule.onNodeWithTag("home-favorites").assertDoesNotExist()
        rule.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        try {
            favorite.assertIsDisplayed().assertIsFocused()
        } catch (error: AssertionError) {
            val home = rule.onNodeWithTag("home-content").printToString(maxDepth = 4)
            throw AssertionError("$error\n$home", error)
        }
    }

    @Test fun selectedRemoteFocusHasASeparateDarkEdgeInAllFourThemes() {
        var season by mutableStateOf(TvSeason.AUTUMN)
        val focus = FocusRequester()
        rule.runOnUiThread {
            rule.activity.setContent {
                TvDisplayTheme(TvDisplaySettings(reduceMotion = true, season = season)) {
                    val input = LocalInputModeManager.current
                    LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard); focus.requestFocus() }
                    Box(Modifier.padding(16.dp)) {
                        TvAction("已选分类", Modifier.width(200.dp).focusRequester(focus), selected = true,
                            navigationItem = true) {}
                    }
                }
            }
        }
        val action = rule.onNodeWithText("已选分类")
        for (value in TvSeason.entries) {
            rule.runOnIdle { season = value }
            val bitmap = action.assertIsFocused().captureToImage().asAndroidBitmap()
            val center = bitmap.width / 2
            val colors = (0 until bitmap.height / 4).map { bitmap.getPixel(center, it) }
            val bright = colors.indexOf(value.palette.focus.toArgb())
            val dark = colors.indexOf(value.palette.background.toArgb())
            val fill = colors.indexOf(value.palette.accent.toArgb())
            assertTrue("${value.id}: focus ring=$bright, dark edge=$dark, selected fill=$fill",
                bright >= 0 && dark > bright && fill > dark)
        }
    }

    @Test fun narrowSourceAndMusicKeepTheirPrimaryControlsReadableAtDoubleText() {
        val song = Media("owned-song-200", "local", "1", "原创音乐验收样本", summary = "本地媒体", domain = "music")
        var page by mutableStateOf("来源")
        var mediaPickerRequests = 0
        rule.runOnUiThread {
            val activity = rule.activity
            val model = ViewModelProvider(activity)[AppModel::class.java]
            activity.setContent {
                val pixels = activity.resources.displayMetrics
                val density = pixels.heightPixels / 540f
                val config = android.content.res.Configuration(LocalConfiguration.current).apply {
                    screenWidthDp = (pixels.widthPixels / density).toInt()
                    screenHeightDp = 540
                    uiMode = (uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK.inv()) or
                        android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
                }
                CompositionLocalProvider(LocalConfiguration provides config, LocalDensity provides Density(density, 2f)) {
                    FreedeskApp(AppState(page = page, music = listOf(song)), model, null, {},
                        { mediaPickerRequests++ }, {}, {}, 0)
                }
            }
        }
        fun readable(text: String): androidx.compose.ui.geometry.Rect {
            val node = rule.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed()
            val layout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layout)) }
            assertFalse(text, layout.single().hasVisualOverflow)
            return node.fetchSemanticsNode().boundsInRoot
        }
        assertTrue(readable("搜索来源名称").bottom < readable("仓库管理").top)
        rule.onNodeWithText("仓库管理").performClick()
        rule.onNodeWithText("选择 JSON 文件").assertIsDisplayed()
        rule.runOnIdle { page = "音乐" }
        readable("添加本地媒体")
        readable("正在播放")
        readable(song.title)
        rule.onNodeWithText("添加本地媒体").performClick()
        rule.runOnIdle { assertEquals(1, mediaPickerRequests) }
    }

    @Test fun liveProgrammeSummaryAdaptsAndBackRestoresItsSettingsButton() {
        val source = Source("owned-live-layout", "本地直播样本", "https://example.invalid/live.m3u", -1)
        val channel = Media("owned-live-channel", source.id, "1", "山谷纪实频道", domain = "live")
        val now = System.currentTimeMillis()
        val programmes = listOf("群山入海", "山谷列车", "松林深处", "第四条节目").mapIndexed { index, title ->
            val start = now + (index - 1) * 900_000L + 300_000L
            Programme("valley", title, start, start + 900_000L)
        }
        val state = AppState(page = "直播", sources = listOf(source), selectedSource = source.id,
            activeRepository = source.origin, items = listOf(channel),
            epg = EpgGuide(mapOf("valley" to setOf(channel.title)), mapOf("valley" to programmes)))
        var narrow by mutableStateOf(false)
        rule.runOnUiThread {
            val activity = rule.activity
            val model = ViewModelProvider(activity)[AppModel::class.java]
            activity.setContent {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val width = if (narrow) 580 else 1100
                    val density = minOf(constraints.maxWidth / width.toFloat(), constraints.maxHeight / 660f)
                    val settings = TvDisplaySettings(layoutWidth = width.toFloat(), layoutHeight = 660f,
                        television = true, effectiveFontScale = if (narrow) 2f else 1f, reduceMotion = true)
                    androidx.tv.material3.MaterialTheme {
                        CompositionLocalProvider(LocalDensity provides Density(density, settings.effectiveFontScale),
                            LocalTvDisplay provides settings, LocalReduceMotion provides true,
                            androidx.tv.material3.LocalContentColor provides settings.season.palette.text) {
                            val input = LocalInputModeManager.current
                            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
                            Box(Modifier.size(width.dp, 660.dp).testTag("live-layout-under-test").padding(12.dp)) {
                                LivePage(state, model, null, remember { FocusRequester() }, {}) {}
                            }
                        }
                    }
                }
            }
        }
        fun bounds(text: String) = rule.onNodeWithText(text, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        fun save(name: String) {
            val bitmap = rule.onNodeWithTag("live-layout-under-test").captureToImage().asAndroidBitmap()
            File(rule.activity.filesDir, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        assertTrue(bounds("频道 · 1").right < bounds("确认频道开始预览").left)
        assertTrue(bounds("确认频道开始预览").right < bounds("群山入海").left)
        assertTrue(bounds("群山入海").bottom < bounds("山谷列车").top)
        assertTrue(bounds("山谷列车").bottom < bounds("松林深处").top)
        rule.onNodeWithText("第四条节目").assertDoesNotExist()
        save("seasonal-live-wide.png")

        rule.runOnIdle { narrow = true }
        val preview = bounds("确认频道开始预览")
        val channelAction = rule.onNode(hasText(channel.title) and hasClickAction()).assertIsDisplayed()
        val channelRow = channelAction.fetchSemanticsNode().boundsInRoot
        assertTrue(channelRow.bottom < preview.top)
        assertTrue(channelRow.left <= preview.left && preview.right <= channelRow.right)
        val title = rule.onNodeWithText("直播", useUnmergedTree = true).assertIsDisplayed()
        title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { layout ->
            val result = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            assertTrue(layout(result)); assertFalse(result.single().hasVisualOverflow)
        }
        save("seasonal-live-200.png")
        channelAction.assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        val fullscreen = rule.onNodeWithText("进入全屏").assertIsDisplayed().assertIsFocused()
        fullscreen.performKeyInput { pressKey(Key.DirectionLeft) }
        channelAction.assertIsFocused()
        val guideSettings = rule.onNodeWithText("节目单设置")
        guideSettings.performScrollTo().performClick()
        rule.onNodeWithText("节目单地址").assertIsFocused()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        guideSettings.assertIsDisplayed().assertIsFocused()
    }

    @Test fun homeAndPersonalListsReflectNewHistoryFavoritesAndRepositoryScope() {
        val a = Source("owned-a", "自有甲仓", "https://example.invalid/a", 1, origin = "owned-a")
        val b = a.copy(id = "owned-b", name = "自有乙仓", url = "https://example.invalid/b", origin = "owned-b")
        val movie = Media("owned-home-movie", a.id, "movie", "自有继续观看影片",
            lines = listOf(PlayLine("自有", listOf(Episode("第1集", "https://example.invalid/video1"), Episode("第2集", "https://example.invalid/video2")))))
        val completed = movie.copy(id = "owned-completed", title = "自有已看完影片")
        val song = Media("owned-song", "local", "song", "自有最近歌曲", domain = "music")
        val favorite = movie.copy(id = "owned-favorite", sourceId = b.id, title = "自有收藏影片")
        val recent = History(movie, "第1集", 30000, 120000, 2, "自有")
        val history = listOf(History(song, "歌曲", 1000, 120000, 3), recent, History(completed, "第1集", 120000, 120000, 1))
        val origins = setOf(a.origin, b.origin)
        var state by mutableStateOf(AppState(sources = listOf(a, b), activeRepository = a.origin,
            enabledRepositories = origins, favorites = listOf(favorite), history = history))
        rule.runOnUiThread { rule.activity.setContent {
            val model = ViewModelProvider(rule.activity)[AppModel::class.java]
            FreedeskApp(state, model, null, {}, {}, {}, {}, 0)
        } }
        rule.onNodeWithText("继续上次播放 · 第1集").assertIsDisplayed()
        rule.runOnUiThread { state = state.copy(sources = listOf(a.copy(enabled = false), b)) }
        rule.onNodeWithText("查看详情").assertIsDisplayed()
        rule.runOnUiThread { state = state.copy(sources = listOf(a, b), enabledRepositories = setOf(b.origin)) }
        rule.onNodeWithText("查看详情").assertIsDisplayed()
        rule.runOnUiThread {
            state = state.copy(enabledRepositories = origins, history = listOf(history.first(), recent.copy(episode = "第2集"), history.last()))
        }
        rule.onNodeWithText("继续上次播放 · 第2集").assertIsDisplayed()
        rule.runOnUiThread { state = state.copy(page = "我的") }
        rule.onNodeWithContentDescription("自有继续观看影片 · 第2集 · 00:30").assertIsDisplayed()
        rule.onNodeWithContentDescription("自有最近歌曲 · 歌曲 · 00:01").assertIsDisplayed()
        rule.onNodeWithText("自有已看完影片").assertDoesNotExist()
        rule.onNodeWithText("收藏").performClick()
        rule.onNodeWithContentDescription("自有收藏影片").assertIsDisplayed()
        rule.runOnUiThread { state = state.copy(favorites = emptyList()) }
        rule.onNodeWithContentDescription("自有收藏影片").assertDoesNotExist()
        rule.onNodeWithText("继续观看").performClick()
        rule.runOnUiThread { state = state.copy(history = listOf(history.first(), recent.copy(position = 45000), history.last())) }
        rule.onNodeWithContentDescription("自有继续观看影片 · 第1集 · 00:45").assertIsDisplayed()
        rule.runOnUiThread { state = state.copy(page = "首页") }
        rule.onNodeWithText("继续上次播放 · 第1集").assertIsDisplayed()
        rule.onNodeWithText("00:45 / 02:00").assertIsDisplayed()
    }

}
