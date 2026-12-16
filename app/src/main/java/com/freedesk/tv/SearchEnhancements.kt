package com.freedesk.tv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

/**
 * 搜索体验增强（模块 5）：
 * 1. 热门榜单快捷热词（离线精选词立即可见 + 后台低优刷新豆瓣公开热播榜，6 小时缓存，零阻塞首帧）；
 * 2. 指定搜索源勾选过滤（按逗号分隔持久化禁用源 ID，屏蔽慢源/低质源后聚合搜索更干净更快）。
 */
internal object SearchEnhancements {
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    val FALLBACK_HOT_TERMS: List<String> = listOf(
        "哪吒之魔童闹海", "唐探1900", "流浪地球2", "沙丘2", "周处除三害",
        "庆余年", "繁花", "漫长的季节", "三体", "狂飙",
        "凡人修仙传", "吞噬星空", "鬼灭之刃", "奥本海默", "星际穿越", "肖申克的救赎",
    )

    @Volatile private var cachedHotTerms: List<String> = emptyList()
    @Volatile private var cachedAtMs: Long = 0L

    fun parseDisabledSourceIds(raw: String): Set<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    fun encodeDisabledSourceIds(ids: Set<String>): String =
        ids.map { it.trim() }.filter { it.isNotEmpty() }.sorted().joinToString(",")

    fun filterEnabledSearchSources(sources: List<Source>, disabledIds: Set<String>): List<Source> =
        sources.filter { it.enabled && it.supported && it.searchable && it.id !in disabledIds }

    /**
     * 排序并稳定保持搜索命中子源列表：
     * - 已展示过的子源在流式搜索期间保持既有相对位置，避免用户浏览切换子源时发生跳位或丢焦；
     * - 新命中的子源按「4K/原盘/蓝光优先 → 命中数量降序」追加；
     * - 仅当当前还没有锁定顺序（如新一轮搜索首批命中）时执行完整排序。
     */
    fun orderSearchHitSources(
        statuses: List<SearchSourceStatus>,
        countsBySource: Map<String, Int>,
        previousOrder: List<String>,
        preserveExistingOrder: Boolean,
    ): List<SearchSourceStatus> {
        val hitList = statuses.filter { (countsBySource[it.sourceId] ?: 0) > 0 }
        if (hitList.isEmpty()) return emptyList()
        val comparator = compareByDescending<SearchSourceStatus> {
            it.name.contains("4K", ignoreCase = true) || it.name.contains("原盘") || it.name.contains("蓝光")
        }.thenByDescending { countsBySource[it.sourceId] ?: 0 }
        if (!preserveExistingOrder || previousOrder.isEmpty()) {
            return hitList.sortedWith(comparator)
        }
        val byId = hitList.associateBy { it.sourceId }
        val ordered = ArrayList<SearchSourceStatus>(hitList.size)
        val seen = HashSet<String>(hitList.size)
        previousOrder.forEach { id ->
            val st = byId[id]
            if (st != null && seen.add(id)) ordered += st
        }
        hitList.filter { it.sourceId !in seen }
            .sortedWith(comparator)
            .forEach { ordered += it }
        return ordered
    }

    /** 解析豆瓣公开热门接口返回的片名列表（纯函数可单测）。 */
    fun parseDoubanHotTitles(jsonText: String, limit: Int = 16): List<String> {
        if (jsonText.isBlank()) return emptyList()
        return runCatching {
            val root = JSONObject(jsonText)
            val subjects = root.optJSONArray("subjects") ?: root.optJSONArray("items") ?: return emptyList()
            val out = LinkedHashSet<String>(limit)
            for (i in 0 until subjects.length()) {
                val obj = subjects.optJSONObject(i) ?: continue
                val title = obj.optString("title").trim()
                    .substringBefore(' ')
                    .take(20)
                if (title.length >= 2) {
                    out += title
                    if (out.size >= limit) break
                }
            }
            out.toList()
        }.getOrDefault(emptyList())
    }

    /** 获取热门搜索词：先返回缓存或精选词，后台 6 小时最多刷新一次豆瓣热播榜（单次 3.5s 超时静默降级）。 */
    suspend fun fetchHotTerms(forceRefresh: Boolean = false): List<String> {
        val now = System.currentTimeMillis()
        val cached = cachedHotTerms
        if (!forceRefresh && cached.isNotEmpty() && now - cachedAtMs < CACHE_TTL_MS) {
            return cached
        }
        val fetched = withContext(Dispatchers.IO) {
            val merged = LinkedHashSet<String>(20)
            val urls = listOf(
                "https://movie.douban.com/j/search_subjects?type=movie&tag=%E7%83%AD%E9%97%A8&page_limit=10&page_start=0",
                "https://movie.douban.com/j/search_subjects?type=tv&tag=%E7%83%AD%E9%97%A8&page_limit=10&page_start=0",
            )
            for (url in urls) {
                runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", UA)
                        .header("Referer", "https://movie.douban.com/")
                        .build()
                    HostHttp.catalog.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body?.byteStream()?.use { it.readBytesBounded(256 * 1024).toString(Charsets.UTF_8) }.orEmpty()
                            merged += parseDoubanHotTitles(body, limit = 10)
                        }
                    }
                }
            }
            merged.take(16)
        }
        return if (fetched.size >= 6) {
            cachedHotTerms = fetched
            cachedAtMs = now
            fetched
        } else {
            if (cached.isNotEmpty()) cached else FALLBACK_HOT_TERMS
        }
    }
}
