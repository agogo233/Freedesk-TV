package com.freedesk.tv

import android.content.ComponentName
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PlaybackDescriptionDeviceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun sameSeriesSharesDescriptionAndNewMediaOwnsSubtitleSelection() {
        val activity = rule.activity
        val longLine = PlayLine("自有长线路", List(1_600) { n ->
            Episode("长剧第${n + 1}集", "file:///owned-description/$n.mp4")
        })
        val shortLine = PlayLine("自有短线路", listOf(Episode("新内容第1集", "file:///owned-description/new.mp4")))
        val first = Media("owned-description-first", "local", "first", "长线路样本", lines = listOf(longLine))
        val second = Media("owned-description-second", "local", "second", "替换样本", lines = listOf(shortLine))
        val controller = rule.runOnUiThread {
            val token = SessionToken(activity, ComponentName(activity, PlaybackService::class.java))
            MediaController.Builder(activity, token).buildAsync()
        }.get(12, TimeUnit.SECONDS)
        val binding = AtomicReference<String?>()

        fun await(label: String) {
            rule.waitUntil(10_000) { rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        }
        fun select(media: Media, line: PlayLine, index: Int) {
            val episode = line.episodes[index]
            val item = playbackItem(media, episode, line.name)
            rule.runOnUiThread { controller.setMediaItem(item) }
            rule.waitUntil(10_000) { rule.runOnIdle { controller.currentMediaItem?.mediaId == item.mediaId } }
            await("${media.title} · ${episode.name}")
            binding.set(null)
            rule.onNodeWithText("字幕").performScrollTo().performClick()
            val picker = "选择外挂字幕文件（SRT／ASS／SSA）"
            rule.waitUntil(10_000) { rule.onAllNodes(hasText(picker) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText(picker).performScrollTo().assertIsEnabled().performClick()
            rule.waitUntil(5_000) { binding.get() != null }
            assertEquals(subtitleKey(media.id, episode.name), binding.get())
        }

        try {
            rule.runOnUiThread {
                controller.stop(); controller.clearMediaItems()
                activity.setContent { androidx.tv.material3.MaterialTheme {
                    PlaybackScreen(controller, {}, 0, {}, {}, pickSubtitle = binding::set)
                } }
            }
            select(first, longLine, 0)
            select(first, longLine, 1)
            select(second, shortLine, 0)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putInt("playbackDescriptionPid", android.os.Process.myPid())
                putInt("playbackDescriptionDistinctPayloads", 2)
                putInt("playbackDescriptionSelections", 3)
            })
        } finally {
            rule.runOnUiThread { activity.setContent {}; controller.stop(); controller.clearMediaItems(); controller.release() }
        }
    }
}
