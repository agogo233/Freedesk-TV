package com.freedesk.compatlab

import androidx.test.platform.app.InstrumentationRegistry
import com.freedesk.tv.NativeElf
import dalvik.system.DexClassLoader
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** Fixed recorded root probes. Neither method enables a main application source. */
class NewwexProtectedLoaderDeviceTest {
    @Test fun recordedCurrentRootCreatesItsProtectedLoader() {
        require(InstrumentationRegistry.getArguments().getString("currentNewwexLoaderProbe") == "true")
        probe(search = false)
    }
    @Test fun recordedCurrentRootSearchesOneDeclaredSite() {
        require(InstrumentationRegistry.getArguments().getString("currentNewwexSearchProbe") == "true")
        probe(search = true)
    }
    private fun probe(search: Boolean) {
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        val siteKey = args.getString("newwexSiteKey") ?: "花卷"
        val sites = mapOf("花卷" to "AiNewHuaJuanGuard", "WexAiGuaZi" to "WexAiGuaZiGuard", "WexAiDuBoKu" to "WexAiDuBoKuGuard")
        val siteName = requireNotNull(sites[siteKey])
        val keyword = args.getString("newwexKeyword") ?: "斯图尔特未能拯救世界"
        require(keyword in setOf("斯图尔特未能拯救世界", "庆余年"))
        val homeFirst = args.getString("newwexHomeBeforeSearch") == "true"
        val reportFile = File(context.filesDir, if (search) "newwex-protected-search-$siteName.json" else "newwex-protected-loader.json")
        val report = JSONObject().put("status", "running").put("mainSourceApproved", false)
            .put("siteSearchInvoked", false).put("loginInvoked", false).put("playbackInvoked", false)
        fun stage(value: String) { report.put("phase", value); reportFile.writeText(report.toString(2)) }
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) }, 30, TimeUnit.SECONDS)
        try {
            com.github.catvod.crawler.SpiderDebug.resetDiagnostics()
            stage("verify-root")
            val bytes = inst.context.assets.open("source-newwex-root-612.jar").use { it.readBytes() }
            val digest = LabRuntime.hash(bytes)
            assertEquals("3fc5cfd4cb2d9eaa30dc7e0da13aaf4cdfc27a6e4d3df2e42560258441cc57ff", digest)
            report.put("rootSha256", digest).put("process64Bit", android.os.Process.is64Bit())
            val folder = File(context.codeCacheDir.canonicalFile, "newwex-loader-$digest").apply { mkdirs() }
            require(folder.absoluteFile == folder.canonicalFile)
            val archive = File(folder, "runtime.jar")
            if (archive.exists()) assertEquals(digest, LabRuntime.hash(archive.readBytes()))
            else archive.outputStream().use { output -> check(archive.setReadOnly()); output.write(bytes) }
            val pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
            val nativeEntry = if (android.os.Process.is64Bit()) "assets/wexguard_v8.so" else "assets/wexguard_v7.so"
            ZipFile(archive).use { zip ->
                val native = zip.getInputStream(requireNotNull(zip.getEntry(nativeEntry))).use { it.readBytes() }
                require(NativeElf.inspect(native).supportsPageSize(pageSize))
                report.put("nativeEntry", nativeEntry).put("nativeSha256", LabRuntime.hash(native)).put("pageSize", pageSize)
            }
            stage("load-host-engine")
            com.whl.quickjs.android.QuickJSLoader.init()
            val loader = DexClassLoader(archive.absolutePath, context.codeCacheDir.absolutePath, null, context.classLoader)
            stage("load-root-init")
            val init = loader.loadClass("com.github.catvod.spider.Init")
            assertSame(loader, init.classLoader)
            stage("initialize-protected-loader")
            init.getMethod("init", android.content.Context::class.java).invoke(null, context.applicationContext)
            stage("verify-protected-loader")
            val protectedLoader = init.getMethod("loader").invoke(null)
            assertTrue(protectedLoader is DexClassLoader)
            report.put("loaderClass", protectedLoader.javaClass.name)
                .put("protectedLoaderDescription", protectedLoader.toString().take(2000))
                .put("protectedLoaderCreated", true).put("status", "passed")
            if (search) {
                val name = "com.github.catvod.spider.$siteName"
                report.put("siteClass", name).put("siteKey", siteKey).put("keyword", keyword).put("homeBeforeSearch", homeFirst)
                stage("create-declared-site")
                val spider = loader.loadClass(name).getDeclaredConstructor().newInstance() as com.github.catvod.crawler.Spider
                spider.siteKey = siteKey
                val delegateFields = spider.javaClass.superclass.declaredFields.filter {
                    com.github.catvod.crawler.Spider::class.java.isAssignableFrom(it.type) && !java.lang.reflect.Modifier.isStatic(it.modifiers)
                }
                report.put("delegateClasses", org.json.JSONArray(delegateFields.map { field -> field.isAccessible = true; field.get(spider)?.javaClass?.name }))
                spider.initApi(com.github.catvod.crawler.SpiderApi(context.applicationContext))
                stage("initialize-declared-site")
                spider.init(context.applicationContext, "")
                if (homeFirst) {
                    stage("load-site-home")
                    val home = spider.homeContent(true)
                    report.put("homeBytes", home.toByteArray().size)
                        .put("homeClassCount", runCatching { JSONObject(home).optJSONArray("class")?.length() ?: 0 }.getOrDefault(0))
                }
                stage("search-first-page")
                report.put("siteSearchInvoked", true); reportFile.writeText(report.toString(2))
                val result = spider.searchContent(keyword, false, "1")
                require(result.toByteArray().size <= 1024 * 1024)
                report.put("responseBytes", result.toByteArray().size).put("responseSha256", LabRuntime.hash(result.toByteArray()))
                val list = JSONObject(result).getJSONArray("list")
                report.put("resultCount", list.length()).put("searchCallCompleted", true)
                    .put("titles", org.json.JSONArray((0 until minOf(list.length(), 10)).map { list.optJSONObject(it)?.optString("vod_name") }))
                spider.destroy()
            }
            stage("complete")
        } catch (failure: Throwable) {
            val causes = generateSequence(failure) { it.cause }.take(10).toList()
            report.put("status", "failed").put("errorClass", causes.last().javaClass.name)
                .put("errorMessage", causes.last().message?.take(500))
                .put("failureStack", causes.last().stackTraceToString().take(8000))
            reportFile.writeText(report.toString(2))
            throw failure
        } finally {
            report.put("sourceDiagnostics", com.github.catvod.crawler.SpiderDebug.diagnostics())
            reportFile.writeText(report.toString(2))
            watchdog.shutdown()
        }
    }
}
