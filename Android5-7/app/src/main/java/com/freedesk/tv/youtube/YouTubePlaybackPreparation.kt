package com.freedesk.tv.youtube

import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable

internal data class YouTubePrepareKey(val videoId: String, val height: Int, val authenticated: Boolean, val accountEpoch: Int, val format: String = "")

/** One speculative request, two short-lived memory entries. Clicks join the same request. No video autoplay. */
internal class YouTubePlaybackPreparation(parent: CoroutineScope,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val resolve: suspend (YouTubePrepareKey) -> TvPlayback) : Closeable {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private data class Entry(val value: TvPlayback, val expires: Long)
    private data class Pending(val key: YouTubePrepareKey, val task: Deferred<TvPlayback>)
    private val lock = Any(); private val cache = linkedMapOf<YouTubePrepareKey, Entry>()
    private var pending: Pending? = null; private var serial = 0L
    private fun request(key: YouTubePrepareKey): Deferred<TvPlayback> = synchronized(lock) {
        cancelPendingUnless(key)
        cache.entries.removeAll { it.value.expires <= clock() }
        cache.remove(key)?.let { entry -> cache[key] = entry; return@synchronized CompletableDeferred(entry.value) }
        pending?.takeIf { it.key == key && it.task.isActive }?.let { return@synchronized it.task }
        val ticket = ++serial
        val task = scope.async(start = CoroutineStart.LAZY) {
            val result = resolve(key)
            val expires = listOf(result.video, result.audio, result.sabr?.url.orEmpty()).mapNotNull {
                it.toHttpUrlOrNull()?.queryParameter("expire")?.toLongOrNull()
            }.minOrNull()?.let { ((it * 1000) - wallClock() - 30_000).coerceIn(0, 90_000) } ?: 90_000L
            synchronized(lock) { if (ticket == serial) {
                if (expires > 0) cache[key] = Entry(result, clock() + expires)
                while (cache.size > 2) cache.remove(cache.keys.first())
                pending = null
            } }
            result
        }
        pending = Pending(key, task); task.start(); task
    }
    fun prefetch(key: YouTubePrepareKey) { request(key) }
    suspend fun get(key: YouTubePrepareKey): TvPlayback = request(key).await()
    fun cancelPending() = cancelPendingUnless(null)
    fun cancelPendingUnless(keep: YouTubePrepareKey?) = synchronized(lock) {
        val previous = pending ?: return@synchronized
        if (previous.key == keep) return@synchronized
        serial++
        pending = null
        previous.task.cancel()
    }
    fun invalidate(key: YouTubePrepareKey) = synchronized(lock) { cache.remove(key); if (pending?.key == key) cancelPending(); Unit }
    fun clear() = synchronized(lock) { cancelPending(); cache.clear() }
    override fun close() { clear(); scope.cancel() }
}
