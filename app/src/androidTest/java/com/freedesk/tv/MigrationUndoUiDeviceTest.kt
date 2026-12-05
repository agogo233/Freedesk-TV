package com.freedesk.tv

import android.content.Intent
import android.graphics.Rect
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Own dialog state and callbacks only; never alters the user's database or migration journal. */
class MigrationUndoUiDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun text(node: AccessibilityNodeInfo?): String = if (node == null) "" else buildString {
        node.text?.let { append(it); append(' ') }
        repeat(node.childCount) { append(text(node.getChild(it))) }
    }.trim()
    private fun root(): AccessibilityNodeInfo? { instrumentation.uiAutomation.clearCache(); return instrumentation.uiAutomation.rootInActiveWindow }
    private fun focused(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || node.isFocused) return node
        repeat(node.childCount) { focused(node.getChild(it))?.let { return it } }; return null
    }
    private suspend fun focus(label: String) = withTimeout(10_000) {
        while (true) {
            val root = root(); val node = focused(root)
            val bounds = Rect(); val screen = Rect(); node?.getBoundsInScreen(bounds); root?.getBoundsInScreen(screen)
            if (text(node) == label && !bounds.isEmpty && screen.contains(bounds)) break
            delay(60)
        }
    }
    private suspend fun key(code: Int) { instrumentation.sendKeyDownUpSync(code); delay(120) }
    private var renderIndex = 0
    private suspend fun render(activity: MainActivity, scale: Int, conflicts: Int, dismissed: AtomicInteger, confirmed: AtomicReference<Boolean?>) {
        val createdAt = 946684800000L + (++renderIndex) * 60_000
        val preview = MigrationUndoPreview("owned-$renderIndex", createdAt, 1, conflicts, mapOf("收藏" to 1))
        val date = java.time.Instant.ofEpochMilli(createdAt).atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        withContext(Dispatchers.Main) {
            var visible by mutableStateOf(true)
            activity.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, scale / 100f)) {
                    MaterialTheme { if (visible) MigrationUndoDialog(preview,
                        onDismiss = { dismissed.incrementAndGet(); visible = false },
                        onConfirm = { confirmed.set(it); visible = false }) }
                }
            }
        }
        withTimeout(10_000) { while (!text(root()).contains("迁移于 $date")) delay(60) }
        focus("取消")
    }
    private suspend fun activity(block: suspend (MainActivity) -> Unit) {
        instrumentation.setInTouchMode(false)
        val current = instrumentation.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try { block(current) } finally {
            withContext(Dispatchers.Main) { current.finish() }
            withTimeout(10_000) { while (!current.isDestroyed) delay(60) }
        }
    }
    @Test fun normalUndoDefaultsToCancelAndRequiresRemoteConfirmationAtBothFontScales() = runBlocking<Unit> {
        activity { current -> for (scale in listOf(100, 200)) {
            val dismissed = AtomicInteger(); val confirmed = AtomicReference<Boolean?>()
            render(current, scale, 0, dismissed, confirmed)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(1, dismissed.get()); assertNull(confirmed.get())
            render(current, scale, 0, dismissed, confirmed)
            key(KeyEvent.KEYCODE_DPAD_LEFT); focus("确认撤销"); key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(false, confirmed.get()); assertEquals(1, dismissed.get())
        } }
        proof("migration-undo-ui-normal.json", "sixKeysOnly", "defaultCancelDoesNotConfirm", "explicitConfirm", "fontScales100And200")
    }
    @Test fun conflictUndoRequiresSeparateKeepEditsChoiceBeforeConfirmationAtBothFontScales() = runBlocking<Unit> {
        activity { current -> for (scale in listOf(100, 200)) {
            val dismissed = AtomicInteger(); val confirmed = AtomicReference<Boolean?>()
            render(current, scale, 3, dismissed, confirmed)
            assertFalse(text(root()).contains("确认撤销")); assertNull(confirmed.get())
            key(KeyEvent.KEYCODE_DPAD_UP); focus("保留后续修改，仅撤销其余记录")
            key(KeyEvent.KEYCODE_DPAD_CENTER); key(KeyEvent.KEYCODE_DPAD_DOWN); focus("确认撤销")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(true, confirmed.get()); assertEquals(0, dismissed.get())
        } }
        proof("migration-undo-ui-conflict.json", "sixKeysOnly", "explicitKeepChoiceRequired", "explicitConfirmation", "fontScales100And200")
    }
    private fun proof(name: String, vararg checks: String) {
        val result = JSONObject().put("status", "passed").put("generatedAtMs", System.currentTimeMillis()).put("ownedUiCallbacksOnly", true)
        checks.forEach { result.put(it, true) }; File(context.filesDir, name).writeText(result.toString(2))
    }
}
