package com.freedesk.tv.youtube

import java.util.concurrent.CompletableFuture

/** Called on the player thread; only confirmed identical checkpoints may skip disk work. */
internal class PositionCheckpoint(private val save: (Long, Long) -> CompletableFuture<SnapshotWriteQueue.Result>) {
    private var last: Triple<Long, Long, Boolean>? = null
    private var ticket: CompletableFuture<SnapshotWriteQueue.Result>? = null

    fun submit(position: Long, duration: Long, playing: Boolean) {
        if (duration <= 0) return
        val value = Triple(position, duration, playing)
        val previous = ticket
        // A pending write can fail between the exception check and getNow().
        // Inspect only terminal tickets; pending or failed writes must be retried.
        if (value == last && previous != null && previous.isDone && !previous.isCompletedExceptionally &&
            previous.getNow(null) == SnapshotWriteQueue.Result.WRITTEN) return
        last = value
        ticket = save(position, duration)
    }
}
