package com.freedesk.tv

import org.junit.Assert.*
import org.junit.Test

class CatalogOptimizationTest {
    @Test fun browseSnapshotsKeepCursorAndFocusWithoutExtendingTheirLifetime() {
        var now = 100L
        val cache = CatalogPageCache(clock = { now }, ttlMs = 60)
        val row = Media("one", "cms", "one", "Owned")
        val source = Source("cms", "Owned", "https://example.org/api", 1, origin = "owned")
        val saved = CatalogBrowseSnapshot(source, setOf("owned"), "movie", mapOf("year" to "2025"),
            CatalogPage(listOf(Category("movie", "Movies")), listOf(row), 2, 9), 3, true, "route", "one", 0, now)
        cache.rememberBrowse(saved)
        assertSame(saved, cache.browseSnapshot("route", setOf("owned")))
        assertNull(cache.browseSnapshot("route", setOf("other")))
        // An empty or failed newer route must never restore a previous successful category.
        assertNull(cache.browseSnapshot("empty-new-category", setOf("owned")))
        cache.rememberBrowse(saved.copy(page = saved.page.copy(media = emptyList())))
        assertNull(cache.browseSnapshot("route", setOf("owned")))
        cache.rememberBrowse(saved)
        now = 150
        cache.rememberBrowse(saved)
        assertEquals(3, cache.browseSnapshot("route", setOf("owned"))!!.nextPage)
        now = 160
        assertNull(cache.browseSnapshot("route", setOf("owned")))
    }

    @Test fun browseAndPageCachesShareItemBudgetAndExcludeExecutableSources() {
        val cache = CatalogPageCache(clock = { 100 }, maxItems = 3)
        val source = Source("cms", "Owned", "https://example.org/api", 1, origin = "owned")
        val page = CatalogPage(emptyList(), listOf(Media("one", "cms", "one", "Owned"), Media("two", "cms", "two", "Owned")), 1, 1)
        val saved = CatalogBrowseSnapshot(source, setOf("owned"), "", emptyMap(), page, 2, false, "route", "two", 1, 100)
        cache.put(source, "", 1, emptyMap(), page)
        cache.rememberBrowse(saved)
        assertNull(cache.get(source, "", 1))
        assertSame(saved, cache.browseSnapshot("route", setOf("owned")))
        cache.clear()
        cache.rememberBrowse(saved.copy(source = source.copy(kind = 3)))
        assertNull(cache.browseSnapshot("route", setOf("owned")))
        cache.rememberBrowse(saved.copy(source = source.copy(kind = -1)))
        assertNull(cache.browseSnapshot("route", setOf("owned")))
    }

    private val source = Source("cms", "测试", "https://example.org/api", 1,
        siteConfig = """{"categories":["电影","电视剧","综艺","动漫"]}""")
    @Test fun aliasesKeepServerIdsAndUnmatchedWhitelistKeepsUsableMenus() {
        val categories = listOf(Category("m-100", "电影片"), Category("series-x", "连续剧"), Category("v", "综艺片"), Category("a", "动漫片"))
        assertEquals(categories, source.visibleCategories(categories))
        assertEquals(categories, source.copy(siteConfig = """{"categories":["不存在"]}""").visibleCategories(categories))
        assertEquals("动漫", categoryGroup(" 动画片 "))
    }
    @Test fun cmsParentDeclarationsKeepChildrenAndRouteToRealLeafIds() {
        val page = CatalogParser.json("""{"class":[{"type_id":"movie-root","type_pid":0,"type_name":"电影片"},{"type_id":"action-real","type_pid":"movie-root","type_name":"动作片"},{"type_id":"series-root","type_pid":0,"type_name":"连续剧"},{"type_id":"series-real","type_pid":"series-root","type_name":"国产剧"}],"list":[]}""", source)
        assertEquals(listOf("movie-root", "series-root"), categoryRoots(page.categories).map { it.id })
        assertEquals(listOf("action-real"), categoryDescendants(page.categories, "movie-root").map { it.id })
        assertEquals("action-real", cmsCategoryTarget(page.categories, "movie-root"))
        assertEquals("series-real", cmsCategoryTarget(page.categories, "series-root"))
        assertEquals("movie-root", categoryRootId(page.categories, "action-real"))
        assertEquals("action-real", cmsCategoryTarget(page.categories, "action-real"))
        assertEquals("", cmsCategoryTarget(page.categories, ""))
        assertEquals("missing", cmsCategoryTarget(page.categories, "missing"))
    }
    @Test fun malformedHierarchyTerminatesAndFlatSourcesKeepTheirIds() {
        val cycle = listOf(Category("a", "电影", "b"), Category("b", "动作", "a"))
        assertEquals("a", cmsCategoryTarget(cycle, "a"))
        assertEquals("a", categoryRootId(cycle, "a"))
        assertEquals(cycle, categoryRoots(cycle))
        assertEquals("12", cmsCategoryTarget(listOf(Category("12", "电影")), "12"))
        val nested = listOf(Category("root", "电影"), Category("branch", "分组", "root"), Category("leaf", "动作", "branch"))
        assertEquals("leaf", cmsCategoryTarget(nested, "root"))
    }

    @Test fun configuredHierarchyKeepsRootPriorityAndDeclarationOrderAcrossOverlaps() {
        val rows = listOf(Category("deep", "三级分类", "branch"), Category("series-leaf", "国产剧", "series"),
            Category("branch", "动作片", "movie"), Category("movie", "电影片", "deep"),
            Category("series", "连续剧"), Category("series-other", "其他剧", "series"))
        val configured = source.copy(siteConfig = """{"categories":["「电视剧」"," 动作片 ","电影","电影片"]}""")
        assertEquals(listOf("series", "branch", "movie", "series-leaf", "series-other", "deep"),
            configured.visibleCategories(rows).map(Category::id))
        assertEquals(listOf("deep", "branch"), categoryDescendants(rows, "movie").map(Category::id))
        assertEquals("", configured.categoryWarning(rows))
        val unmatched = source.copy(siteConfig = """{"categories":["不存在"]}""")
        assertEquals(rows, unmatched.visibleCategories(rows))
        assertTrue(unmatched.categoryWarning(rows).contains("原始分类 ID"))
    }
    @Test fun dynamicFilterFlagAcceptsBooleanAndNumericDeclarations() {
        assertTrue(source.copy(siteConfig = """{"filterable":true}""").filterable)
        assertTrue(source.copy(siteConfig = """{"filterable":1}""").filterable)
        assertFalse(source.copy(siteConfig = """{"filterable":false}""").filterable)
        assertFalse(source.copy(siteConfig = """{"filterable":0}""").filterable)
    }
    @Test fun nestedPayloadKeepsOriginalCategoryAndNumericMediaIds() {
        val page = CatalogParser.json("""{"data":{"class":[{"id":"原始-20","name":"电影片"}],"list":[{"vod_id":28,"vod_name":"同名"}],"page":2,"pagecount":5}}""", source)
        assertEquals("原始-20", page.categories.single().id)
        assertEquals("28", page.media.single().remoteId)
        assertEquals(2, page.page)
        assertEquals(5, page.pageCount)
    }
    @Test fun emptyListIsValidButErrorEnvelopeIsNotAnEmptyCatalog() {
        assertTrue(CatalogParser.json("""{"list":[],"page":1,"pagecount":1}""", source).media.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.json("""{"code":403,"msg":"denied"}""", source) }
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.json("""{"list":{}}""", source) }
    }
    @Test fun batchesUseRowsAndStableIdsInsteadOfTitles() {
        assertEquals(80, CatalogBatch.target(4)); assertEquals(100, CatalogBatch.target(5)); assertEquals(40, CatalogBatch.target(2))
        val a = Media("a", "cms", "1", "同名")
        val b = Media("b", "cms", "2", "同名")
        assertEquals(listOf(a,b), CatalogBatch.merge(listOf(a), listOf(a,b)))
    }
    @Test fun playbackFailuresAreStagedWithoutLeakingUpstreamCredentials() {
        val failure = sourcePlaybackFailure(source, IllegalArgumentException("https://media.example/?token=PRIVATE"))
        assertEquals(PlaybackFailureStage.PLAYER_CONTENT, failure.stage)
        assertFalse(failure.message!!.contains("PRIVATE"))
        val dynamic = source.copy(kind = 3)
        assertEquals(PlaybackFailureStage.RUNTIME_GATE, sourcePlaybackFailure(dynamic, IllegalArgumentException()).stage)
    }
}
