package com.freedesk.tv

/** A published search list retains its source groups so rendering does not scan prior results again. */
internal class GroupedSearchResults(
    private val rows: List<Media>,
    val bySource: Map<String, List<Media>>,
) : AbstractList<Media>(), RandomAccess {
    override val size: Int get() = rows.size
    override fun get(index: Int): Media = rows[index]
    override fun iterator(): Iterator<Media> = rows.iterator()
}

/** Used serially by one search request. Published lists and groups are kept as snapshots. */
internal class SearchResultCollector {
    private val items = CatalogBatch.Items(emptyList())
    private var published = GroupedSearchResults(emptyList(), emptyMap())

    fun append(incoming: List<Media>): GroupedSearchResults {
        val rows = items.append(incoming)
        if (rows.size == published.size) return published
        val groups = published.bySource.toMutableMap()
        for ((source, additions) in rows.subList(published.size, rows.size).groupBy { it.sourceId }) {
            groups[source] = groups[source]?.plus(additions) ?: additions
        }
        return GroupedSearchResults(rows, groups).also { published = it }
    }
}
