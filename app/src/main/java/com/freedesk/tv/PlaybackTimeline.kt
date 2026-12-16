package com.freedesk.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.tv.material3.Text

internal fun playbackSeekTarget(position: Long, delta: Long, duration: Long): Long? {
    if (duration <= 0) return null
    val current = position.coerceIn(0, duration)
    return if (delta >= 0) current + delta.coerceAtMost(duration - current)
    else current + delta.coerceAtLeast(-current)
}

@Composable
internal fun PlaybackTimeline(controller: Player, position: Long, duration: Long, step: Long,
    liveDomain: Boolean, preview: Long?, onPreview: (Long?) -> Unit, focus: FocusRequester, returnFocus: FocusRequester,
    onInteraction: () -> Unit,
    introSkipMs: Long = 0L, outroSkipMs: Long = 0L) {
    var focused by remember { mutableStateOf(false) }
    val previewTarget = remember(controller.currentMediaItem?.mediaId) { java.util.concurrent.atomic.AtomicReference(preview) }
    val debug = LocalContext.current.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    fun trace(message: String) { if (debug) android.util.Log.d("FreedeskSeek", message) }
    SideEffect { if (previewTarget.get() != preview) previewTarget.set(preview) }
    LaunchedEffect(preview) { trace("preview=$preview") }
    val itemSeekable = controller.isCurrentMediaItemSeekable
    val seekCommandAvailable = controller.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
    val seekable = itemSeekable && duration > 0 && seekCommandAvailable
    val live = controller.isCurrentMediaItemLive
    LaunchedEffect(itemSeekable, seekCommandAvailable, duration, live) {
        trace("timeline itemSeekable=$itemSeekable command=$seekCommandAvailable duration=$duration live=$live state=${controller.playbackState}")
    }
    if ((live || liveDomain) && !seekable) {
        Text("直播 · 该资源不支持回看快进", color = Muted, fontSize = 16.sp,
            modifier = Modifier.focusRequester(focus).focusProperties { down = returnFocus }.focusable())
        return
    }
    fun commit(target: Long) {
        if (seekable) { controller.seekTo(target.coerceIn(0, duration)); onInteraction() }
        previewTarget.set(null)
        onPreview(null)
    }
    fun setPreview(target: Long?) { previewTarget.set(target); onPreview(target) }
    val latestCommit by rememberUpdatedState(::commit)
    fun fraction(time: Long) = if (duration > 0) (time.toFloat() / duration).coerceIn(0f, 1f) else 0f
    Column {
        val hint = when {
            !seekable -> if (live) "直播 · 该资源不支持回看快进" else if (duration <= 0) "正在读取时长…" else "该资源不支持快进"
            preview != null -> "定位到 ${timeLabel(preview)} · 确认跳转，返回取消"
            focused -> "左右调整 ${step / 1000} 秒 · 长按加速 · 确认跳转"
            live -> "可回看直播"
            liveDomain -> "节目回看"
            else -> null
        }
        if (hint != null) Text(hint, color = if (focused || preview != null) Amber else Muted, fontSize = 16.sp, maxLines = 2)
        val introFrac = if (!live && !liveDomain && introSkipMs > 0L && duration > 0L) (introSkipMs.toFloat() / duration).coerceIn(0f, 0.35f) else 0f
        val outroFrac = if (!live && !liveDomain && outroSkipMs > 0L && duration > 0L) (outroSkipMs.toFloat() / duration).coerceIn(0f, 0.35f) else 0f
        val curFrac = fraction(preview ?: position)
        if (introFrac > 0f || outroFrac > 0f) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (introFrac > 0f) {
                    Text(
                        "片头 ${timeLabel(introSkipMs)}",
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xD12A2116))
                            .border(1.dp, Color(0x6BE5B358), RoundedCornerShape(6.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        color = Color(0xFFF8DDA0),
                        fontSize = 11.sp,
                    )
                } else Spacer(Modifier.width(1.dp))
                if (outroFrac > 0f) {
                    Text(
                        "片尾 -${timeLabel(outroSkipMs)}",
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xD12A2116))
                            .border(1.dp, Color(0x6BE5B358), RoundedCornerShape(6.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                        color = Color(0xFFF8DDA0),
                        fontSize = 11.sp,
                    )
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(34.dp).focusRequester(focus)
            .onFocusChanged { trace("focus=${it.isFocused} preview=${previewTarget.get()}"); focused = it.isFocused; if (!it.isFocused) setPreview(null) }
            .focusProperties { down = returnFocus }
            .onPreviewKeyEvent { event ->
                trace("key=${event.nativeKeyEvent.keyCode} action=${event.nativeKeyEvent.action} seekable=$seekable preview=$preview")
                if (event.key in listOf(Key.DirectionLeft, Key.DirectionRight)) {
                    if (event.type == KeyEventType.KeyDown) {
                        onInteraction()
                        if (seekable) {
                            val multiplier = when { event.nativeKeyEvent.repeatCount >= 15 -> 6; event.nativeKeyEvent.repeatCount >= 5 -> 3; else -> 1 }
                            val target = playbackSeekTarget(previewTarget.get() ?: position,
                                step * multiplier * if (event.key == Key.DirectionLeft) -1 else 1, duration)
                            trace("target=$target"); setPreview(target)
                        }
                    }
                    true
                } else if (event.key in listOf(Key.DirectionCenter, Key.Enter)) {
                    val target = previewTarget.get()
                    if (target == null) false else {
                        if (event.type == KeyEventType.KeyUp) commit(target)
                        true
                    }
                } else false
            }
            .semantics {
                contentDescription = "触摸播放进度"
                if (seekable) {
                    progressBarRangeInfo = ProgressBarRangeInfo(curFrac, 0f..1f)
                    setProgress { value -> if (value.isFinite()) { commit((duration * value.coerceIn(0f, 1f)).toLong()); true } else false }
                } else disabled()
            }
            .focusable()
            .pointerInput(duration, seekable) {
                detectTapGestures { if (seekable) latestCommit((duration * (it.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)).toLong()) }
            }
            .pointerInput(duration, seekable) {
                var drag = 0f
                detectHorizontalDragGestures(
                    onDragStart = { drag = (it.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f); if (seekable) { onInteraction(); setPreview((duration * drag).toLong()) } },
                    onHorizontalDrag = { change, delta -> if (seekable) { change.consume(); drag = (drag + delta / size.width.coerceAtLeast(1)).coerceIn(0f, 1f); setPreview((duration * drag).toLong()) } },
                    onDragEnd = { if (seekable) latestCommit((duration * drag).toLong()) }, onDragCancel = { setPreview(null) })
            }
            .clip(RoundedCornerShape(10.dp))
            .border(if (focused) 2.dp else 0.dp, if (focused) FocusOutline else Color.Transparent, RoundedCornerShape(10.dp))
            .padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
            val trackShape = RoundedCornerShape(999.dp)
            Box(Modifier.fillMaxWidth().height(7.dp).clip(trackShape).background(Color(0x2EFFF5E0)))
            Box(Modifier.fillMaxWidth(fraction(controller.bufferedPosition)).height(7.dp).clip(trackShape).background(Color(0x45FFF3D1)))
            if (introFrac > 0f) {
                Box(Modifier.align(Alignment.CenterStart).fillMaxWidth(introFrac).height(7.dp).clip(trackShape).background(Color(0x8CF8DDA0)))
            }
            if (outroFrac > 0f) {
                Box(Modifier.align(Alignment.CenterEnd).fillMaxWidth(outroFrac).height(7.dp).clip(trackShape).background(Color(0x70F8DDA0)))
            }
            Box(
                Modifier
                    .fillMaxWidth(curFrac)
                    .height(7.dp)
                    .clip(trackShape)
                    .background(
                        if (seekable) Brush.horizontalGradient(listOf(Color(0xFFE5A93C), Color(0xFFF8DDA0)))
                        else Brush.horizontalGradient(listOf(Muted, Muted))
                    )
            )
            if (seekable) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (curFrac > 0.005f) Spacer(Modifier.weight(curFrac))
                    Box(
                        Modifier
                            .size(if (focused) 18.dp else 14.dp)
                            .clip(CircleShape)
                            .background(Color(0xFFFFFDF7))
                            .border(2.5.dp, Color(0xFFE5A93C), CircleShape)
                    )
                    if (curFrac < 0.995f) Spacer(Modifier.weight((1f - curFrac).coerceAtLeast(0.005f)))
                }
            }
        }
    }
}
