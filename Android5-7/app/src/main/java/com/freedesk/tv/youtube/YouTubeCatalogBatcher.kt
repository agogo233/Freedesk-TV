package com.freedesk.tv.youtube

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** UI-job owned. Overflow stays in bounded memory; never skip unused cards when a service page crosses 100. */
internal class YouTubeCatalogBatcher(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private data class Spill(val scope: String, val page: YouTubePage, val expires: Long)
    private val spills = linkedMapOf<String, Spill>()
    fun clear() = spills.clear()
    fun clearScope(scope: String) { spills.entries.removeAll { it.value.scope == scope } }

    private fun spill(scope: String, page: YouTubePage): String {
        spills.entries.removeAll { it.value.expires <= clock() }
        val key = "batch736:" + UUID.randomUUID()
        spills[key] = Spill(scope, page, clock() + 120_000)
        while (spills.size > 12 || spills.values.sumOf { it.page.items.size } > 1200) spills.remove(spills.keys.first())
        return key
    }

    suspend fun load(scope: String, continuation: String = "", previous: Set<String> = emptySet(), kind: String = "video",
                     onPage: suspend (YouTubePage) -> Unit = {}, fetch: suspend (String) -> YouTubePage): YouTubePage {
        val result = linkedMapOf<String, YouTubeItem>(); val visited = mutableSetOf<String>()
        var next = continuation; var notice = ""
        var snapshot = emptyList<YouTubeItem>()
        val finished = withTimeoutOrNull(45_000) {
            repeat(20) {
                // Cached pages and callbacks may return without suspending: cancellation still owns this batch.
                currentCoroutineContext().ensureActive()
                visited += next
                val response = try {
                    if (next.startsWith("batch736:")) {
                        val saved = spills[next]?.takeIf { it.scope == scope && it.expires > clock() }
                            ?: throw IllegalStateException("目录续页已过期，请刷新列表")
                        saved.page
                    } else fetch(next)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (result.isEmpty()) throw e
                    notice = "已加载${result.size}/100个，部分内容暂不可用，可加载下一页重试"
                    return@withTimeoutOrNull true
                }
                currentCoroutineContext().ensureActive()
                val page = if (response.next.isNotBlank() && response.next in visited) {
                    val reason = "来源重复返回续页，已停止请求"
                    response.copy(next = "", notice = if (response.notice.isBlank()) reason else "$reason · ${response.notice}")
                } else response
                val (accepted, overflow) = withContext(Dispatchers.Default) {
                    val candidates = page.items.asSequence()
                        .filter { it.kind == kind && it.id !in previous && it.id !in result }
                        .distinctBy { it.id }
                        .toList()
                    val remaining = 100 - result.size
                    candidates.take(remaining) to candidates.drop(remaining)
                }
                if (accepted.isNotEmpty()) {
                    accepted.forEach { result[it.id] = it }
                    snapshot = result.values.toList()
                }
                next = if (overflow.isNotEmpty()) spill(scope, page.copy(items = overflow)) else page.next
                notice = when {
                    next.isNotBlank() || result.size == 100 -> page.notice
                    page.notice.isBlank() -> "来源本批仅返回${result.size}/100个，已加载全部可用内容"
                    else -> "已加载${result.size}/100个，${page.notice}"
                }
                onPage(YouTubePage(snapshot, next, notice))
                currentCoroutineContext().ensureActive()
                if (result.size == 100 || next.isBlank()) return@withTimeoutOrNull true
            }
            false
        }
        if (finished != true) notice = "已加载${result.size}/100个，达到本批请求或等待上限，可继续加载"
        return YouTubePage(snapshot, next, notice)
    }
}
