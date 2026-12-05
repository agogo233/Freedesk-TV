package com.freedesk.tv.youtube

import java.security.MessageDigest
import java.util.LinkedHashMap

/** Public catalog pages only. Credentials are represented by a one-way fingerprint, never stored raw. */
internal data class YouTubePageCacheKey(
    val credentialFingerprint: String,
    val section: String,
    val query: String,
    val token: String,
    val owner: String,
) {
    companion object {
        fun create(apiKey: String, section: String, query: String, token: String, owner: String) =
            YouTubePageCacheKey(
                MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray(Charsets.UTF_8))
                    .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') },
                section, query, token, owner,
            )
    }
}

/** Small process-memory cache to reduce repeat Data API calls without persisting public account data. */
internal class YouTubePageCache(
    private val maxEntries: Int = 12,
    private val ttlMillis: Long = 2 * 60 * 1000L,
    private val maxItems: Int = 1200,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val page: YouTubePage, val expiresAt: Long)
    private val entries = LinkedHashMap<YouTubePageCacheKey, Entry>(16, .75f, true)

    init {
        require(maxEntries > 0)
        require(ttlMillis > 0)
        require(maxItems > 0)
    }

    @Synchronized
    fun get(key: YouTubePageCacheKey): YouTubePage? {
        val entry = entries[key] ?: return null
        if (clock() >= entry.expiresAt) {
            entries.remove(key)
            return null
        }
        return entry.page
    }

    @Synchronized
    fun put(key: YouTubePageCacheKey, page: YouTubePage) {
        entries.entries.removeAll { clock() >= it.value.expiresAt }
        if (page.items.size > maxItems) { entries.remove(key); return }
        entries[key] = Entry(page, clock() + ttlMillis)
        while (entries.size > maxEntries || entries.values.sumOf { it.page.items.size } > maxItems) entries.remove(entries.keys.first())
    }

    @Synchronized
    fun clear() = entries.clear()
    @Synchronized
    fun clearRoute(key: YouTubePageCacheKey) {
        entries.keys.removeAll { it.copy(token = "") == key.copy(token = "") }
    }
    @Synchronized
    fun itemCount(): Int = entries.values.filter { clock() < it.expiresAt }.sumOf { it.page.items.size }
}
