package com.freedesk.tv

import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** One command path for the TV controls, notification and media remote keys. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MusicPlayer(private val engine: ExoPlayer, private val beforeReplace: (List<MediaItem>) -> Unit = {}) : ForwardingSimpleBasePlayer(engine) {
    private var navigation = MusicNavigation()
    private val music get() = engine.currentMediaItem?.mediaMetadata?.extras?.getString("domain") == "music"
    private fun ids() = (0 until engine.mediaItemCount).map { engine.getMediaItemAt(it).mediaId }

    init {
        engine.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (music) {
                    val current = engine.currentMediaItem?.mediaId.orEmpty()
                    navigation = navigation.retain(ids().toSet()).visit(current).let { if (it.next == current) it.copy(next = "") else it }
                }
            }
        })
    }
    fun navigationSnapshot(): MusicNavigation {
        navigation = navigation.retain(ids().toSet()).visit(engine.currentMediaItem?.mediaId.orEmpty())
        val timeline = engine.currentTimeline
        val order = buildList {
            var index = timeline.getFirstWindowIndex(true)
            while (index != C.INDEX_UNSET && size < engine.mediaItemCount) {
                add(engine.getMediaItemAt(index).mediaId)
                index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
            }
        }
        return navigation.copy(order = order)
    }
    fun restoreNavigation(saved: MusicNavigation) {
        val ids = ids()
        navigation = saved.retain(ids.toSet()).visit(engine.currentMediaItem?.mediaId.orEmpty())
        val order = navigation.order + ids.filterNot { it in navigation.order }
        if (order.isNotEmpty()) engine.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(order.map { ids.indexOf(it) }.toIntArray(), System.nanoTime()))
    }
    fun playNext(id: String) {
        if (id == engine.currentMediaItem?.mediaId) return
        val saved = navigationSnapshot()
        val order = saved.order.toMutableList()
        if (!order.remove(id)) return
        order.add((order.indexOf(engine.currentMediaItem?.mediaId) + 1).coerceIn(0, order.size), id)
        restoreNavigation(saved.copy(order = order, history = saved.history.take(saved.cursor + 1), next = id))
    }
    fun finishQueuedNext() {
        val index = ids().indexOf(navigation.next)
        if (index < 0) return
        navigation = navigation.copy(next = "")
        if (engine.currentMediaItemIndex != index) engine.seekToDefaultPosition(index)
    }
    override fun getState(): State {
        val state = super.getState()
        if (!music) return state
        return state.buildUpon().setMaxSeekToPreviousPositionMs(3000)
            .setAvailableCommands(state.availableCommands.buildUpon().addAll(
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).build()).build()
    }
    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        beforeReplace(mediaItems)
        navigation = MusicNavigation()
        return super.handleSetMediaItems(mediaItems, startIndex, startPositionMs)
    }
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (!music) return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
        val previous = seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS || seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
        val next = seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
        if (!previous && !next) return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
        navigation = navigation.retain(ids().toSet()).visit(engine.currentMediaItem?.mediaId.orEmpty())
        if (next && navigation.next in ids()) finishQueuedNext()
        else if (previous && engine.currentPosition > 3000) engine.seekTo(0)
        else if (engine.shuffleModeEnabled && (if (previous) navigation.cursor > 0 else navigation.cursor < navigation.history.lastIndex)) {
            navigation = navigation.copy(cursor = navigation.cursor + if (previous) -1 else 1)
            engine.seekToDefaultPosition(ids().indexOf(navigation.history[navigation.cursor]))
        } else if (previous) {
            // In shuffle mode an unvisited permutation predecessor is not listening history.
            if (!engine.shuffleModeEnabled && engine.hasPreviousMediaItem()) engine.seekToPreviousMediaItem() else engine.seekTo(0)
        } else if (engine.hasNextMediaItem()) engine.seekToNextMediaItem()
        return Futures.immediateVoidFuture()
    }
}
