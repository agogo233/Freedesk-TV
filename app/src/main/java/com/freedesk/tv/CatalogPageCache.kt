package com.freedesk.tv

import org.json.JSONObject

internal data class CatalogBrowseSnapshot(val source: Source, val origins: Set<String>, val category: String,
    val filters: Map<String, String>, val page: CatalogPage, val nextPage: Int, val hasMore: Boolean,
    val route: String, val anchor: String, val anchorIndex: Int, val loadedAt: Long)

/**
 * Small stale-while-revalidate cache for VOD directory pages.
 * Live playlists and executable runtime sources are deliberately excluded.
 */
internal class CatalogPageCache(
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val maxPages: Int = 32,
    private val maxItems: Int = 2400,
    private val ttlMs: Long = 300_000
) {
    private data class Entry(val page: CatalogPage, val expiresAt: Long)
    private val entries = object : LinkedHashMap<String, Entry>(8, 0.75f, true) {}
    private val browse = LinkedHashMap<String, CatalogBrowseSnapshot>()

    @Synchronized fun rememberBrowse(snapshot: CatalogBrowseSnapshot) {
        browse.remove(snapshot.route)
        if (!eligible(snapshot.source) || snapshot.page.media.isEmpty() || snapshot.page.media.size > maxItems ||
            clock() - snapshot.loadedAt !in 0 until ttlMs) return
        browse[snapshot.route] = snapshot
        while (browse.size > 3) browse.remove(browse.keys.first())
        trim()
    }
    @Synchronized fun browseSnapshot(route: String, origins: Set<String>): CatalogBrowseSnapshot? {
        browse.entries.removeAll { clock() - it.value.loadedAt !in 0 until ttlMs }
        return browse[route]?.takeIf { it.origins == origins }
    }
    @Synchronized fun forgetBrowse(route: String) { browse.remove(route) }

    private fun trim() {
        // Count shared references conservatively: snapshots do not create a second unbounded cache.
        while (entries.size > maxPages || entries.values.sumOf { it.page.media.size } + browse.values.sumOf { it.page.media.size } > maxItems) {
            if (entries.isNotEmpty()) entries.remove(entries.keys.first())
            else if (browse.isNotEmpty()) browse.remove(browse.keys.first()) else break
        }
    }

    private fun key(source: Source, category: String, page: Int, filters: Map<String, String>): String =
        stableId(source.id, source.configDigest, category, page.toString(),
            JSONObject(filters.toSortedMap()).toString())

    private fun eligible(source: Source): Boolean =
        source.enabled && source.supported && source.kind in setOf(0, 1, 4)

    @Synchronized
    fun get(source: Source, category: String, page: Int, filters: Map<String, String> = emptyMap()): CatalogPage? {
        if (!eligible(source)) return null
        val now = clock()
        entries.entries.removeAll { it.value.expiresAt <= now }
        return entries[key(source, category, page, filters)]?.page
    }

    @Synchronized
    fun put(source: Source, category: String, requestedPage: Int, filters: Map<String, String>, result: CatalogPage) {
        if (!eligible(source) || result.media.isEmpty() || result.media.size > maxItems) return
        val now = clock()
        entries.entries.removeAll { it.value.expiresAt <= now }
        entries[key(source, category, requestedPage, filters)] = Entry(result, now + ttlMs)
        trim()
    }

    @Synchronized
    fun clear() { entries.clear(); browse.clear() }
}

/**
 * 已批准动态源（kind == 3）的进程内短期目录内存缓存（仅缓存目录列表/分类，绝不落盘、绝不缓存播放链接）。
 * 键绑定运行包 SHA-256 与批准时间戳，刷新或撤销批准时自动失效，避免在 4K 子源内切分类/回退时反复重爬外网。
 */
internal class RuntimeCatalogSessionCache(
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val maxPages: Int = 48,
    private val maxItems: Int = 3200,
    private val ttlMs: Long = 900_000L,
) {
    private data class Entry(val page: CatalogPage, val sourceId: String, val expiresAt: Long)
    private data class CategoryEntry(val sourceId: String, val categories: List<Category>, val filters: Map<String, List<CatalogFilter>>, val expiresAt: Long)
    private val entries = object : LinkedHashMap<String, Entry>(8, 0.75f, true) {}
    private val categoryEntries = object : LinkedHashMap<String, CategoryEntry>(12, 0.75f, true) {}
    private val browse = LinkedHashMap<String, CatalogBrowseSnapshot>()

    private fun eligible(source: Source): Boolean =
        source.enabled && source.runtimeApproved && source.kind == 3 && source.runtimeSha256.isNotBlank()

    private fun sourceKey(source: Source): String =
        stableId(source.id, source.configDigest, source.runtimeSha256, source.runtimeApprovedAt.toString())

    private fun key(source: Source, category: String, page: Int, filters: Map<String, String>): String =
        stableId(
            source.id,
            source.configDigest,
            source.runtimeSha256,
            source.runtimeApprovedAt.toString(),
            category,
            page.toString(),
            JSONObject(filters.toSortedMap()).toString(),
        )

    @Synchronized
    fun get(source: Source, category: String, page: Int, filters: Map<String, String> = emptyMap()): CatalogPage? {
        if (!eligible(source)) return null
        val now = clock()
        entries.entries.removeAll { it.value.expiresAt <= now }
        return entries[key(source, category, page, filters)]?.page
    }

    @Synchronized
    fun put(source: Source, category: String, page: Int, filters: Map<String, String>, result: CatalogPage) {
        if (!eligible(source) || result.media.isEmpty() || result.media.size > maxItems) return
        val now = clock()
        entries.entries.removeAll { it.value.expiresAt <= now }
        entries[key(source, category, page, filters)] = Entry(result, source.id, now + ttlMs)
        if (result.categories.isNotEmpty() || result.sourceFilters.isNotEmpty()) {
            putCategoriesLocked(source, result.categories, result.sourceFilters, now)
        }
        while (entries.size > maxPages || entries.values.sumOf { it.page.media.size } > maxItems) {
            if (entries.isEmpty()) break
            entries.remove(entries.keys.first())
        }
    }

    @Synchronized
    fun putCategories(source: Source, categories: List<Category>, filters: Map<String, List<CatalogFilter>>) {
        if (!eligible(source) || (categories.isEmpty() && filters.isEmpty())) return
        putCategoriesLocked(source, categories, filters, clock())
    }

    private fun putCategoriesLocked(source: Source, categories: List<Category>, filters: Map<String, List<CatalogFilter>>, now: Long) {
        categoryEntries.entries.removeAll { it.value.expiresAt <= now }
        val sk = sourceKey(source)
        val prev = categoryEntries[sk]
        val mergedCats = categories.ifEmpty { prev?.categories.orEmpty() }
        val mergedFilters = if (filters.isNotEmpty()) filters else prev?.filters.orEmpty()
        categoryEntries[sk] = CategoryEntry(source.id, mergedCats, mergedFilters, now + ttlMs * 2)
        while (categoryEntries.size > 24) categoryEntries.remove(categoryEntries.keys.first())
    }

    @Synchronized
    fun getCategories(source: Source): Pair<List<Category>, Map<String, List<CatalogFilter>>>? {
        if (!eligible(source)) return null
        val now = clock()
        categoryEntries.entries.removeAll { it.value.expiresAt <= now }
        val entry = categoryEntries[sourceKey(source)] ?: return null
        if (entry.categories.isEmpty()) return null
        return entry.categories to entry.filters
    }

    @Synchronized
    fun rememberBrowse(snapshot: CatalogBrowseSnapshot) {
        browse.remove(snapshot.route)
        if (!eligible(snapshot.source) || snapshot.page.media.isEmpty() || snapshot.page.media.size > maxItems ||
            clock() - snapshot.loadedAt !in 0 until ttlMs) return
        browse[snapshot.route] = snapshot
        while (browse.size > 3) browse.remove(browse.keys.first())
    }

    @Synchronized
    fun browseSnapshot(route: String, origins: Set<String>): CatalogBrowseSnapshot? {
        browse.entries.removeAll { clock() - it.value.loadedAt !in 0 until ttlMs }
        return browse[route]?.takeIf { it.origins == origins && eligible(it.source) }
    }

    @Synchronized
    fun forgetBrowse(route: String) { browse.remove(route) }

    @Synchronized
    fun clearSource(sourceId: String) {
        entries.entries.removeAll { it.value.sourceId == sourceId }
        categoryEntries.entries.removeAll { it.value.sourceId == sourceId }
        browse.entries.removeAll { it.value.source.id == sourceId }
    }

    @Synchronized
    fun clear() { entries.clear(); categoryEntries.clear(); browse.clear() }
}

/**
 * 进程内详情页缓存（仅缓存目录详情元数据与线路列表，绝不落盘、绝不缓存播放签名链接）。
 * TTL 延长至 10 分钟并支持按源精准失效，避免观影或跨源操作误清空全部详情缓存。
 */
internal class VodDetailSessionCache(
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val maxEntries: Int = 64,
    private val ttlMs: Long = 600_000L,
) {
    private data class Entry(val sourceId: String, val media: Media, val expiresAt: Long)
    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {}

    private fun key(source: Source, remoteId: String): String =
        stableId(
            source.id,
            source.configDigest,
            source.runtimeSha256,
            source.runtimeApprovedAt.toString(),
            remoteId,
        )

    @Synchronized
    fun get(source: Source, remoteId: String): Media? {
        if (!source.enabled || !source.supported || remoteId.isBlank()) return null
        val now = clock()
        entries.entries.removeAll { it.value.expiresAt <= now }
        return entries[key(source, remoteId)]?.media
    }

    @Synchronized
    fun put(source: Source, remoteId: String, media: Media) {
        if (!source.enabled || !source.supported || remoteId.isBlank()) return
        if (media.lines.none { it.episodes.isNotEmpty() }) return
        val now = clock()
        entries.entries.removeAll { it.value.expiresAt <= now }
        entries[key(source, remoteId)] = Entry(source.id, media, now + ttlMs)
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
    }

    @Synchronized
    fun clearSource(sourceId: String) { entries.entries.removeAll { it.value.sourceId == sourceId } }

    @Synchronized
    fun clear() { entries.clear() }
}

private fun encodeCatalogPageDisk(page: CatalogPage): JSONObject {
    val root = JSONObject()
        .put("savedAt", System.currentTimeMillis())
        .put("page", page.page)
        .put("pageCount", page.pageCount)
        .put("pageCountKnown", page.pageCountKnown)
        .put("categoriesProvided", page.categoriesProvided)
        .put("filtersProvided", page.filtersProvided)
    val catArray = org.json.JSONArray()
    page.categories.forEach { cat ->
        catArray.put(JSONObject().put("id", cat.id).put("name", cat.name).put("parent", cat.parentId))
    }
    root.put("categories", catArray)
    if (page.sourceFilters.isNotEmpty()) {
        val filtersObj = JSONObject()
        page.sourceFilters.forEach { (catId, list) ->
            val arr = org.json.JSONArray()
            list.forEach { f ->
                val opts = org.json.JSONArray()
                f.options.forEach { o -> opts.put(JSONObject().put("name", o.name).put("value", o.value)) }
                arr.put(JSONObject().put("key", f.key).put("name", f.name).put("options", opts))
            }
            filtersObj.put(catId, arr)
        }
        root.put("sourceFilters", filtersObj)
    }
    val mediaArray = org.json.JSONArray()
    page.media.take(40).forEach { mediaArray.put(it.json()) }
    root.put("media", mediaArray)
    return root
}

private fun decodeCatalogPageDisk(root: JSONObject): CatalogPage? {
    val categories = mutableListOf<Category>()
    val catArray = root.optJSONArray("categories")
    if (catArray != null) {
        for (i in 0 until catArray.length()) {
            val obj = catArray.getJSONObject(i)
            categories += Category(obj.getString("id"), obj.getString("name"), obj.optString("parent"))
        }
    }
    val media = mutableListOf<Media>()
    val mediaArray = root.optJSONArray("media")
    if (mediaArray != null) {
        for (i in 0 until mediaArray.length()) media += Media.from(mediaArray.getJSONObject(i))
    }
    if (media.isEmpty()) return null
    val sourceFilters = linkedMapOf<String, List<CatalogFilter>>()
    root.optJSONObject("sourceFilters")?.let { obj ->
        obj.keys().forEach { catId ->
            val arr = obj.optJSONArray(catId) ?: return@forEach
            val filters = buildList {
                for (i in 0 until arr.length()) {
                    val f = arr.getJSONObject(i)
                    val optsArr = f.optJSONArray("options")
                    val opts = buildList {
                        if (optsArr != null) {
                            for (j in 0 until optsArr.length()) {
                                val o = optsArr.getJSONObject(j)
                                add(CatalogFilterOption(o.getString("name"), o.getString("value")))
                            }
                        }
                    }
                    add(CatalogFilter(f.getString("key"), f.getString("name"), opts))
                }
            }
            if (filters.isNotEmpty()) sourceFilters[catId] = filters
        }
    }
    val rawPage = root.optInt("page", 1).coerceAtLeast(1)
    val rawCount = root.optInt("pageCount", 1)
    val savedKnown = if (root.has("pageCountKnown")) root.optBoolean("pageCountKnown", true) else true
    // 自愈旧版磁盘缓存中遗留的 2147483647 等哨兵值，无需清缓存即可生效。
    val pageCountKnown = savedKnown && rawCount in 1 until CATALOG_PAGE_COUNT_SENTINEL
    val pageCount = if (pageCountKnown) rawCount.coerceAtLeast(rawPage) else rawPage
    return CatalogPage(
        categories = categories,
        media = media,
        page = rawPage,
        pageCount = pageCount,
        categoriesProvided = root.optBoolean("categoriesProvided", categories.isNotEmpty()),
        sourceFilters = sourceFilters,
        filtersProvided = root.optBoolean("filtersProvided", sourceFilters.isNotEmpty()),
        pageCountKnown = pageCountKnown,
    )
}

/** 静态影视源（CMS/远程）首屏磁盘 SWR 缓存，重启或切源时 < 30ms 秒开旧画面并后台刷新。 */
internal class VodCatalogDiskCache(
    private val directory: java.io.File,
    private val ttlMs: Long = 30 * 60_000L,
    private val maxEntries: Int = 24,
) {
    private fun eligible(source: Source) = source.enabled && source.supported && source.kind in setOf(0, 1, 4)

    private fun fileFor(source: Source, category: String): java.io.File {
        val name = stableId(source.id, source.configDigest, category, "vod-swr-v1") + ".json"
        return java.io.File(directory, name)
    }

    @Synchronized
    fun read(source: Source, category: String): CatalogPage? {
        if (!eligible(source)) return null
        val file = fileFor(source, category)
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val savedAt = root.optLong("savedAt", 0L)
            if (System.currentTimeMillis() - savedAt !in 0..ttlMs) {
                file.delete(); return null
            }
            decodeCatalogPageDisk(root)
        }.getOrNull()
    }

    @Synchronized
    fun write(source: Source, category: String, page: CatalogPage) {
        if (!eligible(source) || page.media.isEmpty() || page.page != 1) return
        runCatching {
            directory.mkdirs()
            val target = fileFor(source, category)
            val tmp = java.io.File(directory, "${target.name}.tmp")
            val payload = encodeCatalogPageDisk(page).toString()
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
            val files = directory.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            if (files != null && files.size > maxEntries) {
                files.sortedBy { it.lastModified() }.take(files.size - maxEntries).forEach { it.delete() }
            }
        }
    }

    @Synchronized
    fun clear() {
        runCatching { directory.listFiles()?.forEach { it.delete() } }
    }
}

internal data class TimedDiskCatalog(val page: CatalogPage, val savedAt: Long)

/**
 * 已批准动态源（kind == 3）的首屏目录与分类筛选磁盘 SWR 固化缓存：
 * 仅保存海报/标题/分类元数据（绝不缓存播放直链），缓存键绑定运行包 SHA-256 与批准时间戳，
 * 杀进程冷重启后秒出首屏并避开串行二次爬虫等待。
 */
internal class RuntimeCatalogDiskCache(
    private val directory: java.io.File,
    private val ttlMs: Long = 30 * 60_000L,
    private val maxEntries: Int = 48,
) {
    private fun eligible(source: Source) =
        source.enabled && source.runtimeApproved && source.kind == 3 && source.runtimeSha256.isNotBlank()

    private fun fileFor(source: Source, category: String): java.io.File {
        val name = stableId(
            source.id,
            source.configDigest,
            source.runtimeSha256,
            source.runtimeApprovedAt.toString(),
            category,
            "runtime-swr-v1",
        ) + ".json"
        return java.io.File(directory, name)
    }

    @Synchronized
    fun readTimed(source: Source, category: String): TimedDiskCatalog? {
        if (!eligible(source)) return null
        val file = fileFor(source, category)
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val savedAt = root.optLong("savedAt", 0L)
            if (System.currentTimeMillis() - savedAt !in 0..ttlMs) {
                file.delete(); return null
            }
            val page = decodeCatalogPageDisk(root) ?: return null
            TimedDiskCatalog(page, savedAt)
        }.getOrNull()
    }

    @Synchronized
    fun read(source: Source, category: String): CatalogPage? = readTimed(source, category)?.page

    @Synchronized
    fun write(source: Source, category: String, page: CatalogPage) {
        if (!eligible(source) || page.media.isEmpty() || page.page != 1) return
        runCatching {
            directory.mkdirs()
            val target = fileFor(source, category)
            val tmp = java.io.File(directory, "${target.name}.tmp")
            val payload = encodeCatalogPageDisk(page).toString()
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
            val files = directory.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            if (files != null && files.size > maxEntries) {
                files.sortedBy { it.lastModified() }.take(files.size - maxEntries).forEach { it.delete() }
            }
        }
    }

    @Synchronized
    fun clear() {
        runCatching { directory.listFiles()?.forEach { it.delete() } }
    }
}

