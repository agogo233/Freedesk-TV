package com.freedesk.compatlab

import androidx.test.platform.app.InstrumentationRegistry
import dalvik.system.DexClassLoader
import com.github.catvod.crawler.Spider
import com.github.catvod.crawler.SpiderApi
import com.github.catvod.crawler.SpiderDebug
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Current recorded eggp root and real declared site; preserve its own initialization contract. */
class CurrentEggpSearchDeviceTest {
    @Test fun currentEntryUsesItsActualDeclaredInitializationAndSearch() {
        val args = InstrumentationRegistry.getArguments()
        require(args.getString("currentEggpSearchProbe") == "true")
        val entries = mapOf("瓜子影视" to "Gz360", "独播影视" to "Duboku", "爱看机器人" to "Ikanbot",
            "热播影视" to "AppRJ", "双星" to "ShuangXing", "荐片" to "JianPian", "剧圈99" to "App99",
            "华谊" to "AppDrama", "天堂" to "AppDrama", "苹果" to "AppDrama")
        val key = args.getString("eggpSiteKey") ?: "瓜子影视"
        val entry = requireNotNull(entries[key])
        val keyword = args.getString("eggpKeyword") ?: "庆余年"
        require(keyword in setOf("庆余年", "斯图尔特未能拯救世界"))
        val expected = "ea4b41508b55c6bbb04628dc35634a565c1a1fda6f4226e85e810ed01bc5d65b"
        val inst = InstrumentationRegistry.getInstrumentation(); val context = inst.targetContext
        val suffix = if (entry in setOf("Gz360", "Duboku")) entry else "$entry-$key"
        val file = File(context.filesDir, "current-eggp-$suffix.json")
        val report = JSONObject().put("status", "running").put("siteKey", key).put("keyword", keyword)
            .put("packageInitExplicitlyInvoked", false).put("siteCallsPackageInit", entry == "Gz360")
            .put("mainSourceApproved", false).put("playbackInvoked", false)
            .put("pid", android.os.Process.myPid()).put("realApplicationContextBound", false)
            .put("targetSdkVersion", context.applicationInfo.targetSdkVersion)
        fun stage(value: String) { report.put("phase", value); file.writeText(report.toString(2)) }
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        watchdog.schedule({ android.os.Process.killProcess(android.os.Process.myPid()) }, 30, TimeUnit.SECONDS)
        try {
            SpiderDebug.resetDiagnostics()
            stage("read-current-config")
            val site = LabRuntime.sites(0).single { it.key == key }
            require(site.configHash == "d5fb97263a53a6e8b0c76b3f46126f187c27633de95dbaa0bfd9fa9be51136b3")
            require(site.className == "com.github.catvod.spider.$entry" && site.runtime == "http://47.120.41.246:8025/vip/jar/lubin.php")
            stage("read-current-root")
            val bytes = LabRuntime.get(site.runtime, 32 * 1024 * 1024)
            require(LabRuntime.hash(bytes) == expected) { "Current root has changed; inspect it before running" }
            report.put("rootSha256", expected).put("configSha256", site.configHash)
            val directory = File(context.codeCacheDir.canonicalFile, "eggp-$expected").apply { mkdirs() }
            require(directory.absoluteFile == directory.canonicalFile)
            val archive = File(directory, "runtime.jar")
            if (archive.exists()) require(LabRuntime.hash(archive.readBytes()) == expected)
            else archive.outputStream().use { output -> check(archive.setReadOnly()); output.write(bytes) }
            stage("load-host-engine")
            com.whl.quickjs.android.QuickJSLoader.init()
            val loader = DexClassLoader(archive.absolutePath, context.codeCacheDir.absolutePath, null, context.classLoader)
            // Bind only the real Application required by Init.context(); do not invoke
            // Init.init() here. Gz360 invokes it itself, so the archived implementation
            // remains intact. Its native GoProxy branch is limited to targetSdk < 29;
            // this APK targets 37. Init$UP checks a config flag and displays a version
            // notice, rather than installing APKs. No package checks are patched.
            if (args.getString("eggpBindContext") == "true") {
                stage("bind-context")
                val init = loader.loadClass("com.github.catvod.spider.Init")
                val singleton = init.getMethod("get").invoke(null)
                val fields = init.declaredFields.filter { !Modifier.isStatic(it.modifiers) && android.content.Context::class.java.isAssignableFrom(it.type) }
                require(fields.size == 1)
                fields.single().apply { isAccessible = true }.set(singleton, context.applicationContext)
                report.put("realApplicationContextBound", true)
            }
            stage("initialize-declared-site")
            val spider = loader.loadClass(site.className).getDeclaredConstructor().newInstance() as Spider
            assertSame(loader, spider.javaClass.classLoader)
            spider.siteKey = site.key; spider.initApi(SpiderApi(context.applicationContext))
            spider.init(context.applicationContext, site.ext)
            stage("home")
            val home = spider.homeContent(true)
            require(home.toByteArray().size <= 1024 * 1024)
            report.put("homeBytes", home.toByteArray().size).put("homeClassCount", JSONObject(home).optJSONArray("class")?.length() ?: 0)
            stage("search")
            val text = spider.searchContent(keyword, false, "1")
            require(text.toByteArray().size <= 1024 * 1024)
            val list = JSONObject(text).getJSONArray("list")
            report.put("searchCallCompleted", true).put("searchResults", list.length())
                .put("titles", JSONArray((0 until minOf(10, list.length())).map { list.optJSONObject(it)?.optString("vod_name") }))
                .put("responseSha256", LabRuntime.hash(text.toByteArray())).put("status", "completed")
            if (args.getString("eggpResolvePlayer") == "true") {
                require(list.length() > 0) { "Cannot validate detail/player without search results" }
                stage("detail")
                val detailText = spider.detailContent(listOf(list.getJSONObject(0).getString("vod_id")))
                require(detailText.toByteArray().size <= 1024 * 1024)
                val detail = JSONObject(detailText).getJSONArray("list").getJSONObject(0)
                val lines = detail.getString("vod_play_from").split("$$$")
                val playlists = detail.getString("vod_play_url").split("$$$")
                val index = playlists.indexOfFirst { it.isNotBlank() }; require(index >= 0)
                val episodeList = playlists[index].split('#')
                val episode = episodeList.first().split('$', limit = 2)
                require(episode.size == 2)
                val episodeUrl = episode[1]
                // Bounded shapes only: lengths, schemes, extension buckets, key names. No URLs.
                report.put("detailLineCount", lines.size).put("firstEpisode", episode[0])
                    .put("episodesInFirstLine", episodeList.size)
                    .put("episodeUrlLen", episodeUrl.length)
                    .put("episodeUrlScheme", runCatching { java.net.URI(episodeUrl).scheme }.getOrNull())
                    .put("episodeExt", shapeExt(episodeUrl))
                stage("resolve-player")
                val playerText = spider.playerContent(lines[index], episodeUrl, emptyList())
                require(playerText.toByteArray().size <= 1024 * 1024)
                val player = JSONObject(playerText)
                val playerUrl = player.optString("url")
                val playUrl = player.optString("playUrl")
                report.put("playerResolved", playerUrl.isNotBlank())
                    .put("playerParse", player.optInt("parse")).put("playerJx", player.optInt("jx"))
                    .put("playerUrlLen", playerUrl.length)
                    .put("playerUrlScheme", runCatching { java.net.URI(playerUrl).scheme }.getOrNull())
                    .put("playerUrlHasQuery", playerUrl.contains('?'))
                    .put("playerPlayUrlKind", when {
                        playUrl.isBlank() -> "blank"
                        playUrl.startsWith("http", true) -> "http"
                        playUrl.startsWith("json:", true) -> "json:"
                        playUrl.startsWith("parse:", true) -> "parse:"
                        else -> "other"
                    })
                    .put("playerKeys", JSONArray(player.keys().asSequence().take(16).map { it.take(24) }.toList()))
                    .put("playerHeaderKeyCount", runCatching { player.optJSONObject("header")?.length() ?: 0 }.getOrDefault(0))
            }
            spider.destroy(); stage("complete")
        } catch (failure: Throwable) {
            val causes = generateSequence(failure) { it.cause }.take(10).toList()
            report.put("status", "failed").put("errorClass", causes.last().javaClass.name)
                .put("errorMessage", redact(causes.last().message)?.take(200))
                .put("failureStack", redact(causes.last().stackTraceToString())?.take(8000))
            file.writeText(report.toString(2)); throw failure
        } finally {
            report.put("sourceDiagnostics", SpiderDebug.diagnostics()); file.writeText(report.toString(2))
            watchdog.shutdown()
        }
    }
}

/** Strips URL-shaped tokens so evidence never stores endpoints or query credentials. */
private fun redact(raw: String?): String? =
    raw?.replace(Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+"), "<url>")

/** Extension bucket only: never returns the raw path or query. */
private fun shapeExt(raw: String): String =
    raw.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "")
        .lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,8}")) } ?: "other"
