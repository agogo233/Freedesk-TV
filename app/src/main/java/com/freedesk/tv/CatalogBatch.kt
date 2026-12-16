package com.freedesk.tv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Sequential progressive loading with a request budget and repeated-page protection. */
internal object CatalogBatch {
    const val ROWS = 20
    const val INITIAL_ROWS = 4
    const val INITIAL_MAX_PAGES = 2
    const val MAX_PAGES = 6
    fun target(columns: Int) = columns.coerceIn(1, 20) * ROWS
    /** 首屏优先 4 行（约 20~24 项）即时上屏，滚动接近底部再静默续页，避免首进目录串行拉 6 页拖慢盒子。 */
    fun initialTarget(columns: Int) = columns.coerceIn(1, 20) * INITIAL_ROWS
    fun merge(previous: List<Media>, incoming: List<Media>): List<Media> =
        Items(previous).append(incoming)
    data class Progress(
        val items: List<Media>,
        val nextPage: Int,
        val pageCount: Int,
        val hasMore: Boolean,
        val repeated: Boolean = false,
        val pageCountKnown: Boolean = true,
        val loadedPages: Int = (nextPage - 1).coerceAtLeast(1),
    )

    internal class Items(initial: List<Media>) {
        private val seen = HashSet<String>()
        private var snapshot = initial.filter { seen.add(it.id) }.let { if (it.size == initial.size) initial else it }

        fun append(page: List<Media>): List<Media> {
            val additions = page.filter { seen.add(it.id) }
            if (additions.isNotEmpty()) snapshot = snapshot + additions
            return snapshot
        }
    }

    suspend fun append(initial: Progress, target: () -> Int, pageBudget: Int = MAX_PAGES,
        load: suspend (Int) -> CatalogPage, publish: (Progress) -> Unit): Progress {
        var progress = initial
        var duplicates = 0
        var items: Items? = null
        repeat(pageBudget.coerceIn(0, MAX_PAGES)) {
            if (!progress.hasMore || progress.items.size >= target()) return progress
            val requested = progress.nextPage
            val result = load(requested)
            coroutineContext.ensureActive()
            val merged = withContext(Dispatchers.Default) {
                val pending = items ?: Items(progress.items).also { items = it }
                pending.append(result.media)
            }
            coroutineContext.ensureActive()
            val added = merged.size - progress.items.size
            duplicates = if (added == 0) duplicates + 1 else 0
            val effectiveLoadedPages = if (added > 0) requested else progress.loadedPages

            // 检测每翻一页跟着 +1 的假总页数（如 1/2 -> 2/3 -> 3/4），自动降级为未知总页数。
            val slidingProbe = progress.pageCountKnown &&
                progress.pageCount == requested &&
                result.pageCountKnown &&
                result.pageCount == requested + 1
            val resolvedKnown: Boolean
            val resolvedPageCount: Int
            when {
                slidingProbe -> {
                    resolvedKnown = false
                    resolvedPageCount = effectiveLoadedPages.coerceAtLeast(1)
                }
                result.pageCountKnown && result.pageCount >= requested -> {
                    if (!progress.pageCountKnown && result.pageCount == requested + 1) {
                        resolvedKnown = false
                        resolvedPageCount = effectiveLoadedPages.coerceAtLeast(1)
                    } else {
                        resolvedKnown = true
                        resolvedPageCount = result.pageCount
                    }
                }
                progress.pageCountKnown && progress.pageCount >= requested -> {
                    resolvedKnown = true
                    resolvedPageCount = progress.pageCount
                }
                else -> {
                    resolvedKnown = false
                    resolvedPageCount = effectiveLoadedPages.coerceAtLeast(1)
                }
            }

            val reachedDeclaredEnd = resolvedKnown && requested >= resolvedPageCount
            val hasMore = result.media.isNotEmpty() && !reachedDeclaredEnd && duplicates < 2
            val finalPageCount = if (hasMore) resolvedPageCount else effectiveLoadedPages.coerceAtLeast(1)
            val finalKnown = if (hasMore) resolvedKnown else true
            progress = Progress(
                items = merged,
                nextPage = requested + 1,
                pageCount = finalPageCount,
                hasMore = hasMore,
                repeated = duplicates >= 2,
                pageCountKnown = finalKnown,
                loadedPages = effectiveLoadedPages,
            )
            publish(progress)
        }
        return progress
    }
}
