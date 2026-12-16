package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.tv.material3.Text
import kotlinx.coroutines.delay

/** 从文件路径或标题中提取无损/有损音频格式徽章（无 Android 依赖，纯函数可单测）。 */
internal fun extractAudioFormatBadge(url: String, title: String = ""): String {
    val cleanUrl = url.substringBefore('?').substringBefore('#')
    val candidates = listOf(cleanUrl, title)
    for (raw in candidates) {
        val ext = raw.substringAfterLast('.', "").trim().lowercase()
        when (ext) {
            "flac" -> return "FLAC"
            "dsf", "dff", "dsd" -> return "DSD"
            "ape" -> return "APE"
            "wav" -> return "WAV"
            "alac" -> return "ALAC"
            "aiff", "aif" -> return "AIFF"
            "aac" -> return "AAC"
            "m4a" -> return "M4A"
            "ogg", "oga" -> return "OGG"
            "opus" -> return "OPUS"
            "mp3" -> return "MP3"
            "wma" -> return "WMA"
            "cue" -> return "CUE"
        }
    }
    return ""
}

/** 格式化均衡器频段增益读数（单位毫贝尔 mB -> dB）。 */
internal fun formatEqualizerGainDb(milliBels: Int): String {
    val db = milliBels / 100f
    return when {
        milliBels > 0 -> String.format(java.util.Locale.US, "+%.1f dB", db)
        milliBels < 0 -> String.format(java.util.Locale.US, "%.1f dB", db)
        else -> "0.0 dB"
    }
}

/** 归一化均衡器增益到 [-1f, 1f]，供双向可视化增益柱状条渲染。 */
internal fun equalizerGainFraction(milliBels: Int, minMb: Int, maxMb: Int): Float {
    val maxAbs = maxOf(kotlin.math.abs(minMb), kotlin.math.abs(maxMb)).coerceAtLeast(100)
    return (milliBels.toFloat() / maxAbs.toFloat()).coerceIn(-1f, 1f)
}

/**
 * 音乐模块底部持久迷你播放条（严格位于主列表 Weight 区域之下，满足 Focus Not Obscured）。
 * 仅当当前 MediaController 承载音乐会话时展示，支持上一首 / 播放暂停 / 下一首 / 进入全屏播放页。
 */
@Composable
internal fun MusicMiniPlayerBar(
    controller: MediaController?,
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (controller == null) return
    var title by remember(controller) { mutableStateOf("") }
    var subtitle by remember(controller) { mutableStateOf("") }
    var playing by remember(controller) { mutableStateOf(false) }
    var isMusic by remember(controller) { mutableStateOf(false) }
    var position by remember(controller) { mutableLongStateOf(0L) }
    var duration by remember(controller) { mutableLongStateOf(0L) }
    var hasPrev by remember(controller) { mutableStateOf(false) }
    var hasNext by remember(controller) { mutableStateOf(false) }

    fun sync(player: Player) {
        val item = player.currentMediaItem
        val extras = item?.mediaMetadata?.extras
        val music = extras?.getString("domain") == "music"
        isMusic = music
        if (music && item != null) {
            title = item.mediaMetadata.title?.toString().orEmpty().ifBlank { "正在播放音乐" }
            val artist = item.mediaMetadata.artist?.toString().orEmpty()
            val album = item.mediaMetadata.albumTitle?.toString().orEmpty()
            subtitle = listOf(artist, album).filter(String::isNotBlank).joinToString(" · ")
                .ifBlank { if (player.isPlaying) "正在播放" else "已暂停" }
            playing = player.isPlaying
            position = player.currentPosition.coerceAtLeast(0L)
            duration = player.duration.takeIf { it > 0L } ?: 0L
            hasPrev = player.hasPreviousMediaItem()
            hasNext = player.hasNextMediaItem()
        } else {
            playing = false
        }
    }

    DisposableEffect(controller) {
        sync(controller)
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_TIMELINE_CHANGED,
                        Player.EVENT_MEDIA_METADATA_CHANGED,
                    )
                ) {
                    sync(player)
                }
            }
        }
        controller.addListener(listener)
        onDispose { controller.removeListener(listener) }
    }

    LaunchedEffect(controller, isMusic, playing) {
        if (!isMusic) return@LaunchedEffect
        while (true) {
            position = controller.currentPosition.coerceAtLeast(0L)
            duration = controller.duration.takeIf { it > 0L } ?: 0L
            if (!playing) break
            delay(1000L)
        }
    }

    if (!isMusic) return

    val progress = watchProgress(position, duration)
    val display = LocalTvDisplay.current
    TvSurfaceCard(focused = false, modifier = modifier.fillMaxWidth(), cornerRadius = 14.dp) {
        Column(Modifier.fillMaxWidth()) {
            // 顶部细进度条
            Box(Modifier.fillMaxWidth().height(3.dp).background(ControlOutline.copy(alpha = 0.45f))) {
                if (progress != null && progress > 0f) {
                    Box(Modifier.fillMaxWidth(progress.coerceAtLeast(0.02f)).fillMaxHeight().background(Amber))
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)).background(SelectedSurface),
                    contentAlignment = Alignment.Center,
                ) {
                    ActionIcon(ActionGlyph.MUSIC, Amber, Modifier.size(22.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        title,
                        color = Ink,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val timeHint = if (duration > 0L) " · ${timeLabel(position)} / ${timeLabel(duration)}" else ""
                    Text(
                        "$subtitle$timeHint",
                        color = Muted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!display.largeText) {
                    TvAction("上一首", enabled = hasPrev, compact = true, glyph = ActionGlyph.PREVIOUS) {
                        if (controller.hasPreviousMediaItem()) controller.seekToPreviousMediaItem()
                    }
                }
                TvAction(
                    if (playing) "暂停" else "播放",
                    primary = true,
                    glyph = if (playing) ActionGlyph.PAUSE else ActionGlyph.PLAY,
                ) {
                    if (controller.isPlaying) controller.pause() else controller.play()
                }
                if (!display.largeText) {
                    TvAction("下一首", enabled = hasNext, compact = true, glyph = ActionGlyph.NEXT) {
                        if (controller.hasNextMediaItem()) controller.seekToNextMediaItem()
                    }
                }
                TvAction("正在播放", glyph = ActionGlyph.FULLSCREEN, onClick = onOpenPlayer)
            }
        }
    }
}
