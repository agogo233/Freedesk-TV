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
    data class Progress(val items: List<Media>, val nextPage: Int, val pageCount: Int, val hasMore: Boolean, val repeated: Boolean = false)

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
            duplicates = if (merged.size == progress.items.size) duplicates + 1 else 0
            progress = Progress(merged, requested + 1, result.pageCount,
                result.media.isNotEmpty() && requested < result.pageCount && duplicates < 2, duplicates >= 2)
            publish(progress)
        }
        return progress
    }
}
