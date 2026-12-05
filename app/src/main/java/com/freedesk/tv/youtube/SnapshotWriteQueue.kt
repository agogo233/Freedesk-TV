package com.freedesk.tv.youtube

import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/** Serial IO work. Only pending snapshots with the same key may be replaced.
 * Barriers prevent replacement across a clear/flush operation. No Android state is read here.
 */
internal class SnapshotWriteQueue(private val executor: Executor) {
    enum class Result { WRITTEN, SUPERSEDED }
    private class Entry(val key: String?, val write: () -> Unit) {
        val result = CompletableFuture<Result>()
    }
    private val lock = Any()
    private val queue = ArrayDeque<Entry>()
    private val replaceable = mutableMapOf<String, Entry>()
    private var scheduled = false
    private var retired = false
    // Worker-owned, except rejection bookkeeping under lock before another worker can start.
    private val failedKeys = mutableSetOf<String>()

    fun submit(key: String, write: () -> Unit): CompletableFuture<Result> = enqueue(key, true, write)

    /** All earlier writes finish (or are superseded) before this action starts. */
    fun barrier(write: () -> Unit = {}): CompletableFuture<Result> = enqueue(null, false, write)
    fun writeBarrier(key: String, clearsPrefix: String? = null, write: () -> Unit): CompletableFuture<Result> = enqueue(key, false, {
        write()
        if (!clearsPrefix.isNullOrEmpty()) failedKeys.removeAll { it.startsWith(clearsPrefix) }
    })
    fun flush(): CompletableFuture<Result> = barrier {
        check(failedKeys.isEmpty()) { "A local checkpoint has not been persisted" }
    }
    /** Deletion fences the queue immediately, including submissions from old page instances. */
    fun retire(write: () -> Unit): CompletableFuture<Result> = enqueue(null, false, {
        write()
        failedKeys.clear()
    }, retiring = true)

    private fun enqueue(key: String?, coalesce: Boolean, write: () -> Unit, retiring: Boolean = false): CompletableFuture<Result> {
        val entry = Entry(key, write)
        var replaced: Entry? = null
        var start = false
        synchronized(lock) {
            if (retired && !retiring) {
                entry.result.completeExceptionally(IllegalStateException("Profile has been removed"))
                return entry.result
            }
            if (retiring) retired = true
            if (!coalesce) replaceable.clear()
            else {
                replaced = replaceable.put(requireNotNull(key), entry)
                replaced?.let { queue.remove(it) }
            }
            queue.addLast(entry)
            if (!scheduled) { scheduled = true; start = true }
        }
        // Do not run caller completion callbacks while holding the queue lock.
        replaced?.result?.complete(Result.SUPERSEDED)
        if (start) {
            try { executor.execute(::drain) }
            catch (failure: RuntimeException) {
                val rejected = synchronized(lock) {
                    scheduled = false
                    queue.toList().also {
                        failedKeys.addAll(it.mapNotNull { entry -> entry.key })
                        queue.clear(); replaceable.clear()
                    }
                }
                rejected.forEach { it.result.completeExceptionally(failure) }
            }
        }
        return entry.result
    }

    private fun drain() {
        while (true) {
            val entry = synchronized(lock) {
                if (queue.isEmpty()) { scheduled = false; return }
                queue.removeFirst().also {
                    if (it.key != null && replaceable[it.key] === it) replaceable.remove(it.key)
                }
            }
            try {
                entry.write()
                entry.key?.let(failedKeys::remove)
                entry.result.complete(Result.WRITTEN)
            } catch (failure: Exception) {
                entry.key?.let(failedKeys::add)
                // A failed checkpoint must not prevent subsequent snapshots or clear operations.
                entry.result.completeExceptionally(failure)
            }
        }
    }
}
