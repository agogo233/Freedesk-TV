package com.freedesk.tv.youtube

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SnapshotWriteQueueTest {
    @Test fun pendingWriteFailureCannotEscapeThroughCheckpointDeduplication() {
        // Model completion after the exception-status snapshot was read, before
        // the caller consumes it. This used to make getNow throw on playback.
        val racing = object : java.util.concurrent.CompletableFuture<SnapshotWriteQueue.Result>() {
            override fun isCompletedExceptionally(): Boolean {
                val observed = super.isCompletedExceptionally()
                completeExceptionally(java.io.IOException("owned asynchronous failure"))
                return observed
            }
        }
        var writes = 0
        val checkpoint = PositionCheckpoint { _, _ ->
            writes++
            if (writes == 1) racing else java.util.concurrent.CompletableFuture.completedFuture(SnapshotWriteQueue.Result.WRITTEN)
        }
        checkpoint.submit(12_000, 30_000, false)
        checkpoint.submit(12_000, 30_000, false)
        assertEquals(2, writes)
        checkpoint.submit(12_000, 30_000, false)
        assertEquals("Confirmed retry should be deduplicated", 2, writes)
    }

    @Test fun recoveredExecutorCannotHideRejectedCheckpoint() {
        var reject = true
        val executor = ManualExecutor()
        val writer = SnapshotWriteQueue(Executor { if (reject) throw java.util.concurrent.RejectedExecutionException() else executor.execute(it) })
        assertTrue(writer.submit("position:one") { fail("rejected") }.isCompletedExceptionally)
        reject = false
        writer.submit("queue") { }
        val failed = writer.flush()
        executor.run()
        assertTrue(failed.isCompletedExceptionally)
        writer.submit("position:one") { }
        val repaired = writer.flush()
        executor.run()
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, repaired.get())
    }

    @Test fun identicalPositionOnlySkipsConfirmedWritesAndPauseForcesCheckpoint() {
        val tickets = mutableListOf<java.util.concurrent.CompletableFuture<SnapshotWriteQueue.Result>>()
        val checkpoint = PositionCheckpoint { _, _ -> java.util.concurrent.CompletableFuture<SnapshotWriteQueue.Result>().also(tickets::add) }
        checkpoint.submit(10_000, -1, true)
        assertTrue(tickets.isEmpty())
        checkpoint.submit(10_000, 100_000, true)
        tickets.last().complete(SnapshotWriteQueue.Result.WRITTEN)
        checkpoint.submit(10_000, 100_000, true)
        assertEquals(1, tickets.size)
        checkpoint.submit(10_000, 100_000, false)
        assertEquals(2, tickets.size)
        tickets.last().completeExceptionally(java.io.IOException())
        checkpoint.submit(10_000, 100_000, false)
        assertEquals(3, tickets.size)
        tickets.last().complete(SnapshotWriteQueue.Result.SUPERSEDED)
        checkpoint.submit(10_000, 100_000, false)
        assertEquals(4, tickets.size)
        tickets.last().complete(SnapshotWriteQueue.Result.WRITTEN)
        checkpoint.submit(11_000, 100_000, false)
        assertEquals(5, tickets.size)
    }

    @Test fun flushCannotHideAnotherKeysFailureAndRetryRepairsOnlyItsOwnKey() {
        val executor = ManualExecutor()
        val writer = SnapshotWriteQueue(executor)
        writer.submit("position:one") { throw java.io.IOException("owned failure") }
        writer.submit("queue") { }
        val failedFlush = writer.flush()
        executor.run()
        assertTrue(failedFlush.isCompletedExceptionally)
        writer.submit("route") { }
        val stillFailed = writer.flush()
        executor.run()
        assertTrue(stillFailed.isCompletedExceptionally)
        writer.submit("position:one") { }
        val repaired = writer.flush()
        executor.run()
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, repaired.get())
    }

    @Test fun successfulHistoryClearRepairsPositionFailuresButNotQueueFailure() {
        val executor = ManualExecutor()
        val writer = SnapshotWriteQueue(executor)
        writer.submit("position:one") { throw java.io.IOException() }
        writer.submit("queue") { throw java.io.IOException() }
        writer.writeBarrier("history", clearsPrefix = "position:") { }
        val failed = writer.flush()
        executor.run()
        assertTrue(failed.isCompletedExceptionally)
        writer.writeBarrier("queue") { }
        val success = writer.flush()
        executor.run()
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, success.get())
    }

    @Test fun retirementRejectsLateSnapshotsEvenWhileDeletionIsPendingOrFailed() {
        val executor = ManualExecutor()
        val writer = SnapshotWriteQueue(executor)
        val calls = mutableListOf<String>()
        writer.submit("route") { calls.add("before") }
        val failedDelete = writer.retire { calls.add("failed-delete"); throw java.io.IOException() }
        assertTrue(writer.submit("route") { calls.add("late") }.isCompletedExceptionally)
        executor.run()
        assertTrue(failedDelete.isCompletedExceptionally)
        assertTrue(writer.writeBarrier("queue") { calls.add("late-queue") }.isCompletedExceptionally)
        val retry = writer.retire { calls.add("delete") }
        executor.run()
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, retry.get())
        assertEquals(listOf("before", "failed-delete", "delete"), calls)
    }

    private class ManualExecutor : Executor {
        val tasks = java.util.ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun run() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    @Test fun pendingRouteIsCoalescedWithoutDroppingPositionOrQueue() {
        val executor = ManualExecutor()
        val writer = SnapshotWriteQueue(executor)
        val written = mutableListOf<String>()
        val old = writer.submit("route") { written.add("old route") }
        writer.submit("position") { written.add("position") }
        val latest = writer.submit("route") { written.add("new route") }
        writer.submit("queue") { written.add("queue") }
        assertTrue(written.isEmpty())
        assertEquals(SnapshotWriteQueue.Result.SUPERSEDED, old.get())
        assertFalse(latest.isDone)
        assertEquals(1, executor.tasks.size)
        executor.run()
        assertEquals(listOf("position", "new route", "queue"), written)
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, latest.get())
    }

    @Test fun clearBarrierKeepsOldAndNewSnapshotsOnTheirOwnSide() {
        val executor = ManualExecutor()
        val writer = SnapshotWriteQueue(executor)
        val written = mutableListOf<String>()
        val old = writer.submit("route") { written.add("old") }
        val clear = writer.barrier { written.add("clear") }
        writer.submit("route") { written.add("new") }
        executor.run()
        assertEquals(listOf("old", "clear", "new"), written)
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, old.get())
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, clear.get())
    }

    @Test fun failedWriteIsReportedAndDoesNotBlockClearOrLaterWrites() {
        val executor = ManualExecutor()
        val writer = SnapshotWriteQueue(executor)
        var cleared = false
        val failed = writer.submit("route") { throw java.io.IOException("owned failure") }
        val clear = writer.barrier { cleared = true }
        executor.run()
        assertTrue(failed.isCompletedExceptionally)
        assertTrue(cleared)
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, clear.get())
        val later = writer.submit("route") { }
        executor.run()
        assertEquals(SnapshotWriteQueue.Result.WRITTEN, later.get())
    }

    @Test fun busyDiskDoesNotBlockSubmissionAndActiveWriteIsNeverReplaced() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val writer = SnapshotWriteQueue(executor)
            val first = writer.submit("route") { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = writer.submit("route") { }
            val third = writer.submit("route") { }
            assertFalse(first.isDone)
            assertEquals(SnapshotWriteQueue.Result.SUPERSEDED, second.get())
            assertFalse(third.isDone)
            release.countDown()
            assertEquals(SnapshotWriteQueue.Result.WRITTEN, first.get(5, TimeUnit.SECONDS))
            assertEquals(SnapshotWriteQueue.Result.WRITTEN, third.get(5, TimeUnit.SECONDS))
        } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun executorRejectionCompletesTicketsInsteadOfLeavingAnInfiniteWait() {
        val writer = SnapshotWriteQueue(Executor { throw java.util.concurrent.RejectedExecutionException() })
        assertTrue(writer.submit("route") { fail("must not run") }.isCompletedExceptionally)
        assertTrue(writer.barrier().isCompletedExceptionally)
    }
}
