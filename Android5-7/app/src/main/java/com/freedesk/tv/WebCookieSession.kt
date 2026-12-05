package com.freedesk.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebStorage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A process profile has one host-controlled browser task at a time. This is not a UID sandbox. */
internal object WebCookieSession {
    private val permit = Semaphore(1, true)
    private val main = Handler(Looper.getMainLooper())
    private val cancellations = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()
    fun cancelAll() { cancellations.values.toList().forEach { it() } }

    fun <T> use(context: Context, sourceId: String, pageUrl: String, onCancel: (() -> Unit)? = null, block: () -> T): T {
        check(Looper.myLooper() != Looper.getMainLooper()) { "网页登录态准备不能阻塞主线程" }
        check(permit.tryAcquire(3, TimeUnit.SECONDS)) { "另一个网页任务尚未结束，请稍后重试" }
        if (onCancel != null) cancellations[sourceId] = onCancel
        try {
            val snapshot = WebSessions.load(context, sourceId)
            action { ready ->
                WebStorage.getInstance().deleteAllData()
                CookieManager.getInstance().removeAllCookies { ready(null) }
            }
            if (pageUrl.isNotBlank() && snapshot?.origin == WebSessions.origin(pageUrl)) {
                // getCookie() returns a Cookie header, not a single Set-Cookie value.
                // Restore each pair as a host-only cookie; never widen to a parent domain.
                val pairs = WebSessions.cookiePairs(snapshot.cookie)
                if (pairs.isNotEmpty()) action { ready ->
                    val remaining = java.util.concurrent.atomic.AtomicInteger(pairs.size)
                    val rejected = java.util.concurrent.atomic.AtomicBoolean(false)
                    for (pair in pairs) CookieManager.getInstance().setCookie(snapshot.origin + "/", "$pair; Path=/" +
                        if (snapshot.origin.startsWith("https:")) "; Secure" else "") { accepted ->
                        if (!accepted) rejected.set(true)
                        if (remaining.decrementAndGet() == 0) ready(if (rejected.get()) IllegalStateException("登录态应用失败，请重新登录") else null)
                    }
                }
            }
            return block()
        } finally {
            if (onCancel != null) cancellations.remove(sourceId, onCancel)
            // Release only from the clear callback, so a delayed cleanup cannot erase the next task's cookies.
            val cleared = CountDownLatch(1)
            val cleanupFailure = AtomicReference<Throwable?>(null)
            main.post {
                try {
                    WebStorage.getInstance().deleteAllData()
                    CookieManager.getInstance().removeAllCookies { permit.release(); cleared.countDown() }
                } catch (failure: Throwable) { cleanupFailure.set(failure); cleared.countDown() /* Keep permit held until process reset. */ }
            }
            check(cleared.await(3, TimeUnit.SECONDS)) { "网页登录态清理超时，请重试来源" }
            cleanupFailure.get()?.let { throw IllegalStateException("网页登录态清理失败，请重试来源", it) }
        }
    }

    private fun action(start: ((Throwable?) -> Unit) -> Unit) {
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        main.post {
            try { start { error -> failure.set(error); done.countDown() } }
            catch (error: Throwable) { failure.set(error); done.countDown() }
        }
        check(done.await(3, TimeUnit.SECONDS)) { "网页登录态准备超时，请重试来源" }
        failure.get()?.let { throw it }
    }
}
