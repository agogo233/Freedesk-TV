package com.freedesk.tv

import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import com.freedesk.tv.youtube.YouTubeAccountStore
import com.freedesk.tv.youtube.YouTubeClient
import com.freedesk.tv.youtube.YouTubeSettings
import com.freedesk.tv.youtube.youtubeAccountStorage
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class YouTubeOAuthReturnDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun blankConfigCancelAndBackRestoreAccountSettingsAndCallerFocus() {
        val activity = rule.activity
        check(activity.packageName == "com.freedesk.tv.performance748")
        val storeName = "owned-empty-oauth-" + UUID.randomUUID()
        val store = YouTubeAccountStore(activity, storeName)
        val account = store.addAccount("空白配置验证")
        store.selectAccount(account)
        val storage = youtubeAccountStorage(account)
        val narrow = mutableStateOf(false)
        val device = InstrumentationRegistry.getInstrumentation()
        val verticalList = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
            SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        val inDialog = hasAnyAncestor(isDialog())
        fun action(text: String) = hasText(text) and hasClickAction()
        val entry = action("电视设备OAuth配置") and inDialog
        fun awaitEntry() {
            rule.waitUntil(5_000) { rule.onAllNodes(entry and isFocused()).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(hasText("扫码与账号授权") and inDialog).assertIsDisplayed()
        }
        fun openConfig() {
            rule.onNode(entry).performSemanticsAction(SemanticsActions.RequestFocus)
            device.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            rule.waitUntil(5_000) {
                rule.onAllNodes(hasText("电视设备 OAuth 配置") and inDialog).fetchSemanticsNodes().isNotEmpty()
            }
        }
        try {
            device.setInTouchMode(false)
            rule.runOnUiThread {
                activity.setContent {
                    val normal = LocalDensity.current
                    val density = if (narrow.value) Density(activity.resources.displayMetrics.widthPixels / 320f, 2f) else normal
                    CompositionLocalProvider(LocalDensity provides density) {
                        // Account entry never issues a catalog request. This randomly named store contains no OAuth configuration.
                        YouTubeClient(store, true, {}, { error("Unexpected module exit") })
                    }
                }
            }
            val moduleSettings = action("模块设置")
            rule.waitUntil(8_000) { rule.onAllNodes(action("管理与切换账号")).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(verticalList and hasAnyDescendant(action("账号"))).performScrollToNode(moduleSettings)
            rule.onNode(moduleSettings).performClick()
            val accountGroup = action("账号与本机资料")
            rule.onNode(verticalList and inDialog).performScrollToNode(accountGroup)
            rule.onNode(accountGroup and inDialog).performClick()
            openConfig()
            rule.runOnIdle { narrow.value = true }
            val cancel = action("取消") and inDialog
            rule.onNode(verticalList and inDialog).performScrollToNode(action("取消"))
            val cancelNode = rule.onNode(cancel).fetchSemanticsNode()
            val parent = rule.onNode(isDialog()).fetchSemanticsNode().boundsInRoot
            val save = rule.onNode(action("保存配置") and inDialog).fetchSemanticsNode()
            assertTrue("Actions must wrap at 320dp/200%", cancelNode.positionInRoot.y > save.positionInRoot.y)
            val actionNodes = mutableListOf(save, cancelNode)
            if (BuildConfig.YOUTUBE_OAUTH_CLIENT_ID.isNotBlank() && BuildConfig.YOUTUBE_OAUTH_CLIENT_SECRET.isNotBlank()) {
                actionNodes += rule.onNode(action("使用发行配置") and inDialog).fetchSemanticsNode()
            }
            actionNodes.forEach { node ->
                assertTrue("Button leaves dialog horizontally", node.positionInRoot.x >= parent.left - 1 &&
                    node.positionInRoot.x + node.size.width <= parent.right + 1)
            }
            rule.onNode(cancel).assertIsDisplayed().performClick()
            rule.runOnIdle { narrow.value = false }
            awaitEntry()
            openConfig()
            device.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            awaitEntry()
        } finally {
            rule.runOnUiThread { activity.setContent {} }
            rule.waitForIdle()
            YouTubeSettings.clearProfile(activity, storage)
            activity.deleteSharedPreferences(storage)
            activity.deleteSharedPreferences(storeName)
        }
    }
}
