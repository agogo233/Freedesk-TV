package com.freedesk.tv

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RepositoryDialogFocusDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private enum class Panel(val body: String, val start: String) {
        IMPORT("导入内容说明", "取消"),
        CHOICE("仓库列表说明", "关闭"),
        DELETION("仓库删除说明", "取消"),
        HISTORY("修订列表说明", "关闭"),
        INPUT("输入错误说明", "输入样本地址")
    }

    @Test fun fiveDialogBodiesFollowSeasonAndRemoteFocus() {
        val activity = rule.activity
        val sample = "本地仓库样本"
        val warning = "样本配置包含待审核的来源"
        val source = Source("owned-focus", "本地来源", "https://example.invalid/source", 1)
        val preview = ImportResult(listOf(source), emptyList(), listOf(warning), sample)
        val choices = listOf(LibraryStore.RepositoryChoice(sample, 2, 1))
        val deletion = LibraryStore.RepositoryDeletion(sample, 2, 1, "unused")
        val revisions = LibraryStore.RevisionHistory(sample, 1, listOf(LibraryStore.RevisionSummary(1, 0L, "")))
        val selection = mutableStateOf<Pair<TvSeason, Panel>?>(null)
        val unexpected: () -> Unit = { error("Reading a dialog must not commit, open, or dismiss it") }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        rule.runOnUiThread {
            activity.setContent {
                selection.value?.let { (season, panel) ->
                    TvDisplayTheme(TvDisplaySettings(season = season, reduceMotion = true)) {
                        when (panel) {
                            Panel.IMPORT -> ImportPreviewDialog(preview, emptyList(), unexpected, unexpected) { _, _ -> unexpected() }
                            Panel.CHOICE -> RepositoryChoiceDialog(choices, sample, unexpected) { unexpected() }
                            Panel.DELETION -> RepositoryDeletionDialog(deletion, false, "", unexpected, unexpected)
                            Panel.HISTORY -> RevisionHistoryDialog(revisions, false, "", unexpected) { unexpected() }
                            Panel.INPUT -> TextDialog("添加本地样本", "输入样本地址", unexpected, { unexpected() },
                                error = "样本地址缺少协议，请返回输入框填写完整地址")
                        }
                    }
                }
            }
        }
        for (season in TvSeason.entries) for (panel in Panel.entries) {
            rule.runOnIdle { selection.value = season to panel }
            val body = hasContentDescription(panel.body)
            val start = hasText(panel.start) and hasClickAction() and hasAnyAncestor(isDialog())
            val step = "${season.id}/${panel.body}"
            // Establish a repeatable starting point after each new Android dialog window opens.
            // Both transitions under test are physical DPAD events sent to that window.
            rule.onNode(start).assertIsDisplayed().performSemanticsAction(SemanticsActions.RequestFocus)
            awaitFocus(start, "$step 起点 ${panel.start}")
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
            awaitFocus(body, "$step 进入说明")
            checkOutline(body, season, true, if (panel == Panel.IMPORT) "source-dialog-focus-${season.id}.png" else null)
            instrumentation.sendKeyDownUpSync(if (panel == Panel.INPUT) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_UP)
            awaitFocus(start, "$step 返回 ${panel.start}")
            checkOutline(body, season, false)
            if (panel == Panel.IMPORT) {
                val text = rule.onNodeWithText(warning, useUnmergedTree = true).captureToImage().asAndroidBitmap()
                try {
                    assertTrue("Warning retains ${season.id} accent", (0 until text.height).any { y ->
                        (0 until text.width).any { x -> text.getPixel(x, y) == season.palette.accent.toArgb() }
                    })
                } finally { text.recycle() }
            }
            rule.runOnIdle { selection.value = null }
            rule.waitUntil(5_000) { rule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        }
    }

    private fun awaitFocus(target: SemanticsMatcher, step: String) {
        try {
            rule.waitUntil(5_000) { rule.onAllNodes(target and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        } catch (timeout: ComposeTimeoutException) {
            val focused = rule.onAllNodes(isFocused()).fetchSemanticsNodes().map { it.config.toString() }
            throw AssertionError("$step 遥控焦点未到达，当前焦点 $focused", timeout)
        }
    }

    private fun checkOutline(body: SemanticsMatcher, season: TvSeason, focused: Boolean, filename: String? = null) {
        val dialog = rule.onNode(isDialog())
        val origin = dialog.fetchSemanticsNode().boundsInRoot.topLeft
        val node = rule.onNode(body).assertIsDisplayed()
        if (focused) node.assertIsFocused() else node.assertIsNotFocused()
        val bounds = node.fetchSemanticsNode().boundsInRoot.translate(-origin.x, -origin.y)
        // The body semantics lie inside the 4dp reading inset on four of the panels.
        val radius = ceil(node.fetchSemanticsNode().layoutInfo.density.density * 6).toInt() + 2
        val image = dialog.captureToImage().asAndroidBitmap()
        try {
            val outline = season.palette.focus.toArgb()
            fun line(horizontal: Boolean, side: Float): Boolean {
                val start = if (horizontal) bounds.left else bounds.top
                val end = if (horizontal) bounds.right else bounds.bottom
                val lo = (start + (end - start) * .30f).roundToInt()
                val hi = (start + (end - start) * .70f).roundToInt()
                return (-radius..radius).any { offset ->
                    val axis = side.roundToInt() + offset
                    (lo..hi).all { pos ->
                        val x = if (horizontal) pos else axis
                        val y = if (horizontal) axis else pos
                        x in 0 until image.width && y in 0 until image.height && image.getPixel(x, y) == outline
                    }
                }
            }
            val edges = listOf(line(true, bounds.top), line(true, bounds.bottom), line(false, bounds.left), line(false, bounds.right))
            assertEquals("${season.id} ${node.fetchSemanticsNode().id}, top/bottom/left/right at $bounds",
                List(4) { focused }, edges)
            if (filename != null) File(rule.activity.filesDir, filename).outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }
}
