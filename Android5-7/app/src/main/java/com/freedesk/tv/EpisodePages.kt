package com.freedesk.tv

const val EPISODES_PER_PAGE = 20

data class EpisodeWindow(val entries: List<Episode>, val page: Int, val pageCount: Int)
fun episodeKey(episode: Episode): String = stableId(episode.name, episode.url)
fun followingEpisode(line: PlayLine, current: Episode): Episode? {
    val index = line.episodes.indexOfFirst { it == current }
    return if (index < 0) null else line.episodes.getOrNull(index + 1)
}
fun matchingEpisode(line: PlayLine, name: String): Episode? = line.episodes.singleOrNull { it.name == name }
fun episodeWindow(episodes: List<Episode>, descending: Boolean, page: Int, size: Int = EPISODES_PER_PAGE): EpisodeWindow {
    require(size > 0)
    val count = episodes.lastIndex.coerceAtLeast(0) / size + 1
    val selected = page.coerceIn(0, count - 1)
    val offset = selected * size
    val length = minOf(size, episodes.size - offset)
    val start = if (descending) episodes.size - offset - length else offset
    val entries = episodes.subList(start, start + length).toList()
    return EpisodeWindow(if (descending) entries.asReversed() else entries, selected, count)
}

fun episodePageAtIndex(count: Int, descending: Boolean, index: Int, size: Int = EPISODES_PER_PAGE): Int {
    require(size > 0)
    return if (index !in 0 until count) 0 else (if (descending) count - 1 - index else index) / size
}

fun episodePageFor(episodes: List<Episode>, descending: Boolean, key: String, size: Int = EPISODES_PER_PAGE, indexHint: Int = -1): Int {
    require(size > 0)
    if (key.isEmpty()) return 0
    val index = if (episodes.getOrNull(indexHint)?.let(::episodeKey) == key) indexHint
        else episodes.indexOfFirst { episodeKey(it) == key }
    return episodePageAtIndex(episodes.size, descending, index, size)
}
