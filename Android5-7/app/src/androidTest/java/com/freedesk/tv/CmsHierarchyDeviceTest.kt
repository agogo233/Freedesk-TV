package com.freedesk.tv

import android.content.Intent
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class CmsHierarchyDeviceTest {
    @Test fun ownedCategoryParsingAndNavigationKeepDeclaredOrder() = runBlocking<Unit> {
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val media = JSONArray((1..100).map { index ->
            JSONObject().put("vod_id", "$index").put("vod_name", "本地目录样本 $index")
                .put("vod_content", "<p>用于分类和目录解析的本地说明</p>")
        })
        val proof = JSONObject().put("mediaPerPage", media.length()).put("externalRequests", false)
        withContext(Dispatchers.Default) {
            for ((roots, childrenPerRoot) in listOf(4 to 11, 125 to 3)) {
                val declaredRoots = List(roots) { index -> Category("section-$index", "栏目 $index") }
                val children = declaredRoots.flatMap { root ->
                    List(childrenPerRoot) { index -> Category("${root.id}-child-$index", "子类 $index", root.id) }
                }.asReversed()
                val declarations = children + declaredRoots.asReversed()
                val configuredRoots = declaredRoots.drop(1) + declaredRoots.first()
                val source = Source("owned-cms", "本地目录样本", "http://127.0.0.1/cms", 1,
                    siteConfig = JSONObject().put("categories", JSONArray(configuredRoots.map { "「${it.name}」" })).toString())
                val declared = JSONArray(declarations.map { category -> JSONObject().put("type_id", category.id)
                    .put("type_name", category.name).put("type_pid", category.parentId) })
                val body = JSONObject().put("class", declared).put("list", media).put("page", 1).put("pagecount", 2).toString()
                val expected = configuredRoots + configuredRoots.flatMap { root -> children.filter { it.parentId == root.id } }
                val samples = List(if (declarations.size == 500) 3 else 14) {
                    val started = System.nanoTime()
                    val page = CatalogParser.json(body, source)
                    val elapsed = System.nanoTime() - started
                    assertEquals(expected, page.categories)
                    assertEquals((1..100).map(Int::toString), page.media.map(Media::remoteId))
                    assertTrue(page.media.all { it.summary == "用于分类和目录解析的本地说明" && it.lines.isEmpty() })
                    assertTrue(page.categoriesProvided)
                    assertEquals("", page.notice)
                    elapsed
                }
                proof.put("parse${declarations.size}", JSONObject().put("bodyBytes", body.toByteArray().size)
                    .put("configuredCategories", roots).put("ns", JSONArray(samples)))
            }
        }
        val reversed = List(500) { index -> Category("node-$index", "节点 $index", if (index == 0) "" else "node-${index - 1}") }.asReversed()
        val navigation = List(24) {
            var elapsed = 0L
            inst.runOnMainSync {
                val started = System.nanoTime()
                val found = categoryDescendants(reversed, "node-0")
                elapsed = System.nanoTime() - started
                assertEquals(reversed.dropLast(1), found)
            }
            elapsed
        }
        assertEquals("node-499", cmsCategoryTarget(reversed, "node-0"))
        proof.put("reversed500OnUiThreadNs", JSONArray(navigation)).put("status", "passed")
        File(context.filesDir, "owned-category-timing.json").writeText(proof.toString(2))
    }

    @Test fun ownedBoxCmsFourParentRoutesLoadDeclaredChildren() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("cmsHierarchyProbe") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val context = inst.targetContext
        val app = context.applicationContext as FreedeskApplication
        val source = withContext(Dispatchers.IO) { app.library.sources().first { it.enabled && it.kind == 1 && it.name.contains("量子") } }
        val home = withTimeout(25_000) { CatalogRepository(context).page(source) }
        val activity = inst.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        lateinit var model: AppModel
        inst.runOnMainSync { model = ViewModelProvider(activity).get(AppModel::class.java); model.page("影视") }
        val results = JSONArray()
        val proof = JSONObject().put("status", "running").put("sourceId", source.id).put("routes", results)
        try {
            withTimeout(30_000) { while (model.state.value.busy || model.state.value.sources.isEmpty()) delay(100) }
            for (group in listOf("电影", "连续剧", "综艺", "动漫")) {
                val root = categoryRoots(home.categories).first { categoryGroup(it.name) == group }
                val leaf = cmsCategoryTarget(home.categories, root.id)
                assertNotEquals(root.id, leaf)
                inst.runOnMainSync { model.browse(source, root.id) }
                withTimeout(45_000) { while (model.state.value.busy || model.state.value.catalogLoadingMore) delay(100) }
                val state = model.state.value
                assertEquals(leaf, state.category)
                assertTrue("$group returned no videos", state.items.isNotEmpty())
                assertEquals(root.id, categoryRootId(state.categories, state.category))
                assertTrue(state.items.all { it.sourceId == source.id })
                results.put(JSONObject().put("group", group).put("root", root.id).put("selectedChild", leaf)
                    .put("items", state.items.size).put("nextPage", state.catalogNextPage).put("pageCount", state.pageCount))
            }
            // Process restoration knows the source/category before its in-memory menus are loaded.
            val restoredCategory = model.state.value.category
            val field = AppModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val restoredState = field.get(model) as kotlinx.coroutines.flow.MutableStateFlow<AppState>
            inst.runOnMainSync {
                model.cancel()
                restoredState.value = model.state.value.copy(categories = emptyList())
                model.browse(source, restoredCategory, restoreCategory = true)
            }
            withTimeout(45_000) { while (model.state.value.busy || model.state.value.catalogLoadingMore) delay(100) }
            assertEquals(restoredCategory, model.state.value.category)
            assertEquals(4, categoryRoots(model.state.value.categories).count { categoryGroup(it.name) in listOf("电影", "连续剧", "综艺", "动漫") })
            assertTrue(model.state.value.items.isNotEmpty())
            proof.put("sameSourceEmptyMenusRecovered", true)
            proof.put("status", "passed")
        } finally {
            File(context.filesDir, "cms-hierarchy-750.json").writeText(proof.toString(2))
        }
    }
}
