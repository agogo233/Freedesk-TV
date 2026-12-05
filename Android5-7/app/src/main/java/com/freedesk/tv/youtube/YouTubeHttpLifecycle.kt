package com.freedesk.tv.youtube

import okhttp3.OkHttpClient
import java.util.concurrent.RejectedExecutionException

/** TLS close_notify can write to the socket. Never evict connections in a UI disposal callback. */
internal fun closeYouTubeHttp(http: OkHttpClient) {
    http.dispatcher.cancelAll()
    val executor = http.dispatcher.executorService
    if (executor.isShutdown) return
    try {
        executor.execute {
            try {
                // A cancelled HTTP/2 response can release its connection after cancelAll returns.
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                do {
                    http.connectionPool.evictAll()
                    if (http.connectionPool.connectionCount() == 0) break
                    Thread.sleep(50)
                } while (System.nanoTime() < deadline)
                http.connectionPool.evictAll()
                val remaining = http.connectionPool.connectionCount()
                if (remaining > 0) android.util.Log.w("FreedeskYouTubeClose", "cleanupDeadlineRemainingConnections=$remaining")
            }
            finally { executor.shutdown() }
        }
    } catch (_: RejectedExecutionException) {
        // A concurrent close already scheduled cleanup and shut down this owned dispatcher.
    }
}
