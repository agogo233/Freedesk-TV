package com.freedesk.tv

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.youtube.YouTubeSettings
import com.freedesk.tv.youtube.YouTubeSuggestions
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class YouTubeSuggestionsUiDeviceTest {
    @Test fun enabledAnonymousSuggestionsAppearWithHistoryOffAndDisappearWhenDisabled() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("youtubeSignedPlaybackProbe") == "true")
        val settings = YouTubeSettings(context)
        val proof = JSONObject().put("status", "running").put("query", "NASA")
            .put("credentialsExported", false).put("suggestionTextsExported", false)
        val file = File(context.filesDir, "youtube-suggestions-ui-740.json")
        file.writeText(proof.toString(2))
        var restoreSettings: (() -> Unit)? = null
        try {
            inst.setInTouchMode(false)
            prefsIdle.markUiAction()
            inst.startActivitySync(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            waitFor { !moduleVisible() && nodes().any { it.text?.toString() == "YouTube" && it.isVisibleToUser } }
            stopYouTubeProcess()
            proof.put("setupChildProcessStopped", true)
            refreshSettings()
            val oldHistory = settings.searchHistoryEnabled(); val oldOnline = settings.onlineSearchSuggestionsEnabled()
            val hadRoute = settings.hasRoute(); val oldRoute = settings.route(); val oldVideo = settings.lastVideo()
            restoreSettings = {
                settings.saveSearchHistoryEnabled(oldHistory); settings.saveOnlineSearchSuggestionsEnabled(oldOnline)
                settings.saveLastVideo(oldVideo)
                if (hadRoute) settings.saveRoute(oldRoute) else settings.clearRoute()
                refreshSettings()
                assertTrue("Restored history setting differs", settings.searchHistoryEnabled() == oldHistory)
                assertTrue("Restored online setting differs", settings.onlineSearchSuggestionsEnabled() == oldOnline)
                assertTrue("Restored route presence differs", settings.hasRoute() == hadRoute)
                assertTrue("Restored route differs", settings.route() == oldRoute)
                assertTrue("Restored last video differs", settings.lastVideo() == oldVideo)
            }
            settings.saveSearchHistoryEnabled(false); settings.saveOnlineSearchSuggestionsEnabled(false)
            settings.saveLastVideo(""); settings.clearRoute()
            // This preflight uses only the production anonymous client, without any account access.
            val expected = YouTubeSuggestions().use { it.suggest("NASA") }.filterNot { it.equals("NASA", true) }.toSet()
            proof.put("expectedCount", expected.size)
            assertTrue("Anonymous service returned no usable suggestions", expected.isNotEmpty())
            click("YouTube")
            waitFor { moduleVisible() }; click("搜索")
            waitFor { nodes().any { it.className?.toString() == "android.widget.EditText" } }
            val field = nodes().first { it.className?.toString() == "android.widget.EditText" }
            assertTrue(performUiAction(field, AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "NASA")
            }))
            delay(1200)
            assertFalse("Disabled suggestions must not appear", suggestionVisible(expected))
            waitFor { refreshSettings() }
            assertTrue(settings.lastVideo().isEmpty())
            proof.put("disabledSuggestionsAbsent", true).put("historyDisabled", !settings.searchHistoryEnabled())
                .put("disabledPrefsObservation", prefsIdle.diagnostic())
            click("搜索历史")
            waitFor { nodes().any { it.text?.toString() == "在线搜索建议：关闭" } }
            click("在线搜索建议：关闭")
            waitFor { nodes().any { it.text?.toString() == "在线搜索建议：开启" } }
            click("关闭搜索历史")
            waitFor { nodes().none { it.text?.toString() == "本机搜索历史" } && suggestionVisible(expected) }
            waitFor { refreshSettings() }
            assertFalse(settings.searchHistoryEnabled()); assertTrue(settings.onlineSearchSuggestionsEnabled())
            proof.put("onlineSuggestionsVisibleWithHistoryOff", true).put("enabledPrefsObservation", prefsIdle.diagnostic())
            file.writeText(proof.toString(2))
            click("搜索历史")
            waitFor { nodes().any { it.text?.toString() == "在线搜索建议：开启" } }
            click("在线搜索建议：开启")
            waitFor { nodes().any { it.text?.toString() == "在线搜索建议：关闭" } }
            click("关闭搜索历史")
            waitFor { nodes().none { it.text?.toString() == "本机搜索历史" } && !suggestionVisible(expected) }
            delay(1000)
            assertFalse("Disabled suggestions must stay removed", suggestionVisible(expected))
            waitFor { refreshSettings() }
            assertFalse(settings.onlineSearchSuggestionsEnabled()); assertFalse(settings.searchHistoryEnabled())
            assertTrue(settings.lastVideo().isEmpty())
            assertEquals("", settings.route().query)
            proof.put("suggestionsRemovedWhenDisabled", true).put("noSearchSubmittedOrVideoStarted", true).put("status", "passed")
                .put("removedPrefsObservation", prefsIdle.diagnostic())
        } catch (failure: Throwable) {
            runCatching { refreshSettings() }
            proof.put("status", "failed").put("failureType", failure.javaClass.simpleName)
                .put("failurePrefsObservation", prefsIdle.diagnostic())
            throw failure
        } finally {
            try {
                if (nodes().any { it.text?.toString() == "本机搜索历史" }) {
                    sendUiKey(KeyEvent.KEYCODE_BACK); delay(250)
                }
                if (moduleVisible()) { click("返回 Freedesk"); waitFor { !moduleVisible() }; delay(300) }
            } catch (cleanup: Throwable) {
                proof.put("status", "failed").put("cleanupFailureType", cleanup.javaClass.simpleName)
                throw cleanup
            } finally {
                try {
                    stopYouTubeProcess()
                    proof.put("cleanupChildProcessStopped", true)
                    refreshSettings()
                    restoreSettings?.invoke()
                    proof.put("localSettingsRestored", restoreSettings != null)
                } catch (cleanup: Throwable) {
                    proof.put("status", "failed").put("restoreFailureType", cleanup.javaClass.simpleName)
                    throw cleanup
                } finally { file.writeText(proof.toString(2)) }
            }
        }
    }

    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val prefsIdle by lazy { YouTubePrefsIdleGate(context) }
    private fun refreshSettings(): Boolean { nodes(); return prefsIdle.refresh() }
    private fun sendUiKey(code: Int) { prefsIdle.markUiAction(); inst.sendKeyDownUpSync(code) }
    private fun performUiAction(node: AccessibilityNodeInfo, action: Int, arguments: Bundle? = null): Boolean {
        prefsIdle.markUiAction()
        return node.performAction(action, arguments)
    }
    private suspend fun stopYouTubeProcess() {
        val manager = context.getSystemService(ActivityManager::class.java)
        fun children() = requireNotNull(manager.runningAppProcesses).filter {
            it.processName == context.packageName + ":youtube" &&
                it.uid == context.applicationInfo.uid && it.pid != Process.myPid()
        }
        children().forEach { Process.killProcess(it.pid) }
        withTimeout(5_000) { while (children().isNotEmpty()) delay(50) }
    }
    private fun nodes(): List<AccessibilityNodeInfo> {
        fun children(node: AccessibilityNodeInfo): List<AccessibilityNodeInfo> = listOf(node) +
            (0 until node.childCount).flatMap { index -> node.getChild(index)?.let(::children).orEmpty() }
        return inst.uiAutomation.rootInActiveWindow?.let(::children).orEmpty().also(prefsIdle::observeUi)
    }
    private fun action(text: String): AccessibilityNodeInfo {
        var node = nodes().first { it.text?.toString() == text && it.isVisibleToUser }
        while (!node.isClickable) node = requireNotNull(node.parent)
        return node
    }
    private fun click(text: String) { assertTrue(performUiAction(action(text), AccessibilityNodeInfo.ACTION_CLICK)) }
    private fun moduleVisible() = nodes().any { it.text?.toString() == "返回 Freedesk" }
    private fun suggestionVisible(expected: Set<String>) = nodes().any { node ->
        node.isVisibleToUser && node.className?.toString() != "android.widget.EditText" &&
            node.text?.toString() in expected && runCatching { action(node.text.toString()).isEnabled }.getOrDefault(false)
    }
    private suspend fun waitFor(check: () -> Boolean) { withTimeout(20_000) { while (!check()) delay(100) } }
}
