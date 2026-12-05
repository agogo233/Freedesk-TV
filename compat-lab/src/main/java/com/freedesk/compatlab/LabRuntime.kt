package com.freedesk.compatlab

import android.content.Context
import android.os.Build
import android.os.Process
import com.github.catvod.crawler.Spider
import com.freedesk.tv.NativeElf
import dalvik.system.DexClassLoader
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

internal data class LabSite(val key: String, val name: String, val className: String, val runtime: String, val ext: String, val configHash: String)
internal class LabHttpFailure(val status: Int) : IllegalStateException()

/** Research harness only. Hash pins bind the user's consent, not a production execution profile. */
internal object LabRuntime {
    val configs = listOf("https://example.org/sample-c.json", "https://example.org/sample-a.json", FixedFeimaoScope.CONFIG_URL)
    val roots = mapOf(
        FixedFeimaoScope.RUNTIME_URL to FixedFeimaoScope.ROOT_SHA,
        FixedFeimaoScope.CURRENT_RUNTIME_URL to FixedFeimaoScope.CURRENT_ROOT_SHA,
        "http://47.120.41.246:8025/vip/jar/lubin.php" to "bbf12b041cafe5203221ab7ed985fe859ea726cd67bb1b09e8bfbfec62edec68",
        "http://47.120.41.246:8025/vip/jar/tan3.php" to "8dc39ca132c9cfd548efabe5c2beb3659a78ebfde98b1420335e3242665086ef",
        "http://oss4liview.moji.com/thd_file/2026/10/15/c1421099af98b803800006ea71c9be4e.jpg" to "e7a9b45f010f617356d7b5950440b28675a9f6b11f65e688d1d119b78197f605",
        "https://qiniu.gongxueyun.com/upload/5695330/2026-09-18/leave/466454997_2_1789736334293.jar" to "9def14fd2b8b7c42a98cd140b26c9415cf131d18eda812151b1da5f570658f39",
        "https://z.qiqiv.cn/666/spider.jar" to "3b39d08338d1fd4e2e9d6869ed85eca5197d05816300cfb5b5e03d86a972b5a2")
    private val http = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS).followRedirects(false)
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = publicAddresses(okhttp3.Dns.SYSTEM.lookup(hostname))
        }).build()
    internal fun publicAddresses(addresses: List<java.net.InetAddress>): List<java.net.InetAddress> = addresses.also { values ->
        require(values.isNotEmpty() && values.none { address ->
            val bytes = address.address
            address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress ||
                (bytes.size == 16 && bytes[0].toInt() and 0xfe == 0xfc) ||
                (bytes.size == 4 && bytes[0].toInt() and 255 == 100 && bytes[1].toInt() and 255 in 64..127)
        }) { "调试包下载阶段不允许访问私网地址" }
    }
    internal fun redirect(from: String, location: String?, hop: Int): String {
        require(hop < 5 && !location.isNullOrBlank()) { "运行包重定向缺少目标或次数超限" }
        val current = java.net.URI(from)
        val next = current.resolve(location)
        require(next.scheme in setOf("http", "https") && next.rawUserInfo == null && !next.host.isNullOrBlank())
        require(current.scheme != "https" || next.scheme != "http") { "不允许 HTTPS 降级" }
        return next.toString()
    }
    fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    internal fun searchEvidence(titles: org.json.JSONArray, keyword: String): JSONObject {
        val values = (0 until titles.length()).mapNotNull { titles.opt(it) as? String }.map(String::trim).filter(String::isNotEmpty)
        val exact = keyword.isNotBlank() && values.any { it == keyword.trim() }
        return JSONObject().put("hasSearchResults", values.isNotEmpty()).put("exactKeywordTitleMatched", exact).put("searchMatched", exact)
    }
    internal fun get(url: String, limit: Int): ByteArray {
        require(java.net.URI(url).scheme in setOf("http", "https"))
        var current = url
        for (hop in 0..5) http.newCall(Request.Builder().url(current).header("User-Agent", "okhttp/4.12.0").header("Accept", "*/*").build()).execute().use { response ->
            if (response.code in setOf(301, 302, 303, 307, 308)) {
                current = redirect(current, response.header("Location"), hop)
                return@use
            }
            if (!response.isSuccessful) throw LabHttpFailure(response.code)
            response.body!!.byteStream().use { input ->
                val result = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer); if (count < 0) break
                    require(result.size() + count <= limit) { "响应超过调试限额" }; result.write(buffer, 0, count)
                }
                return result.toByteArray()
            }
        }
        error("运行包重定向失败")
    }
    fun sites(index: Int): List<LabSite> {
        val url = configs[index]
        val bytes = get(url, 8 * 1024 * 1024)
        if (url == FixedFeimaoScope.CONFIG_URL) require(FixedFeimaoScope.knownConfig(hash(bytes))) { "肥猫配置摘要已变化，需要重新核查" }
        val config = JSONObject(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
        val sites = config.getJSONArray("sites")
        require(sites.length() <= 256)
        return (0 until sites.length()).mapNotNull { i ->
            val site = sites.optJSONObject(i) ?: return@mapNotNull null
            val api = site.optString("api")
            if (site.optInt("type") != 3 || !api.startsWith("csp_")) return@mapNotNull null
            val name = "com.github.catvod.spider." + api.removePrefix("csp_")
            require(name.matches(Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+")))
            LabSite(site.getString("key"), site.optString("name"), name, java.net.URI(url).resolve(site.optString("jar", config.optString("spider")).substringBefore(";md5;")).toString(),
                site.opt("ext")?.takeUnless { it == JSONObject.NULL }?.toString().orEmpty(), hash(bytes))
        }.filter { url != FixedFeimaoScope.CONFIG_URL || FixedFeimaoScope.matches(it, "斯图尔特未能拯救世界") }
    }
    data class Prepared(val site: LabSite, val bytes: ByteArray, val sha256: String)
    fun prepare(site: LabSite): Prepared {
        require(site.runtime in roots) { "运行包地址变化，需要重新核查" }
        return inspect(site, get(site.runtime, 32 * 1024 * 1024))
    }
    internal fun inspect(site: LabSite, bytes: ByteArray): Prepared {
        val hash = hash(bytes)
        require(roots[site.runtime] == hash) { "运行包摘要或地址变化，必须重新核查；本调试包拒绝执行新摘要" }
        if (site.runtime in setOf(FixedFeimaoScope.RUNTIME_URL, FixedFeimaoScope.CURRENT_RUNTIME_URL)) require(FixedFeimaoScope.matches(site, "斯图尔特未能拯救世界")) { "肥猫配置与运行包版本不匹配" }
        require(bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) { "响应不是 DEX ZIP" }
        return Prepared(site, bytes, hash)
    }
    fun search(context: Context, prepared: Prepared, keyword: String, repetitions: Int = 1,
               packageInit: Boolean = true, afterSearch: ((Spider, org.json.JSONArray) -> JSONObject)? = null,
               homeFirst: Boolean = false, stage: (String) -> Unit): JSONObject {
        require(hash(prepared.bytes) == prepared.sha256 && roots[prepared.site.runtime] == prepared.sha256)
        if (afterSearch != null) require(prepared.sha256 == FixedFeimaoScope.ROOT_SHA && FixedFeimaoScope.matches(prepared.site, keyword))
        if (!packageInit) require(prepared.sha256 in setOf(FixedFeimaoScope.ROOT_SHA, FixedFeimaoScope.CURRENT_ROOT_SHA) &&
            prepared.site.key in setOf("csp_Jpys", "csp_Gz360") && FixedFeimaoScope.matches(prepared.site, keyword))
        if (prepared.sha256 in setOf(FixedFeimaoScope.ROOT_SHA, FixedFeimaoScope.CURRENT_ROOT_SHA)) require(repetitions == 1 && FixedFeimaoScope.matches(prepared.site, keyword)) { "肥猫实验只接受固定配置、入口、扩展及关键词的一次第一页搜索" }
        require(repetitions == 1 || repetitions == 2 && FixedSearchProbe.matches(prepared, keyword)) { "重复观测仅限固定根包、配置、站点与关键词" }
        stage("准备只读运行包")
        // Android may expose an alias for its app-private base; reject redirects beneath the resolved base.
        val folder = File(context.codeCacheDir.canonicalFile, prepared.sha256).apply { mkdirs() }
        check(folder.canonicalFile == folder.absoluteFile)
        fun write(name: String, bytes: ByteArray): File {
            require(name.matches(Regex("[A-Za-z0-9_.-]+")))
            val file = File(folder, name)
            check(file.canonicalFile == file.absoluteFile)
            if (file.exists()) require(file.isFile && hash(file.readBytes()) == hash(bytes))
            else FileOutputStream(file).use { output -> check(file.setReadOnly()); output.write(bytes); output.fd.sync() }
            check(file.setReadOnly()); return file
        }
        val archive = write("runtime.jar", prepared.bytes)
        val processAbi = Build.SUPPORTED_ABIS.first { (it in setOf("arm64-v8a", "x86_64")) == Process.is64Bit() }
        val pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
        val nativeRows = org.json.JSONArray()
        ZipInputStream(ByteArrayInputStream(prepared.bytes)).use { zip ->
            var count = 0; var expanded = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++count <= 4096 && !entry.name.startsWith('/') && entry.name.split('/').none { it == ".." })
                val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192)
                while (true) { val n = zip.read(buffer); if (n < 0) break; expanded += n
                    require(expanded <= 64 * 1024 * 1024 && out.size() + n <= 16 * 1024 * 1024); out.write(buffer, 0, n) }
                if (!entry.name.endsWith(".so")) continue
                val bytes = out.toByteArray(); val elf = NativeElf.inspect(bytes)
                if (elf.abi != processAbi) continue
                require(elf.supportsPageSize(pageSize)) { "设备页大小与样本原生库不匹配" }
                write(entry.name.substringAfterLast('/'), bytes)
                if (elf.soname.isNotBlank()) write(elf.soname, bytes)
                nativeRows.put(JSONObject().put("entry", entry.name).put("sha256", hash(bytes)).put("aligned16kb", elf.aligned16kb))
            }
        }
        stage("初始化宿主 QuickJS")
        com.whl.quickjs.android.QuickJSLoader.init()
        val loader = if (packageInit) DexClassLoader(archive.absolutePath, context.codeCacheDir.absolutePath, folder.absolutePath, context.classLoader)
        else com.freedesk.tv.RestrictedSourceClassLoader(archive.absolutePath, context.codeCacheDir.absolutePath, context.classLoader,
            setOf("com.github.catvod.spider.GoProxy", "com.github.catvod.spider.merge.G.a"))
        if (packageInit) {
            stage("运行包初始化")
            val init = try { loader.loadClass("com.github.catvod.spider.Init") } catch (_: ClassNotFoundException) { null }
            val method = try { init?.getMethod("init", Context::class.java) } catch (_: NoSuchMethodException) { null }
            method?.let { require(java.lang.reflect.Modifier.isStatic(it.modifiers)); it.invoke(null, context.applicationContext) }
        }
        stage("加载站点类")
        val spider = loader.loadClass(prepared.site.className).getDeclaredConstructor().newInstance() as Spider
        spider.siteKey = prepared.site.key
        stage("初始化站点")
        spider.initApi(com.github.catvod.crawler.SpiderApi(context.applicationContext))
        spider.init(context.applicationContext, prepared.site.ext)
        val homeClasses = if (homeFirst) {
            stage("读取来源首页")
            val home = spider.homeContent(true)
            require(home.toByteArray().size <= 1024 * 1024)
            JSONObject(home).optJSONArray("class")?.length() ?: 0
        } else null
        stage("安装固定搜索诊断")
        val probe = FixedSearchProbe.install(context, loader, prepared, keyword)
        try {
            val attempts = org.json.JSONArray()
            val titles = org.json.JSONArray()
            val candidates = org.json.JSONArray()
            var allBlank = true
            repeat(repetitions) { index ->
                stage("搜索 ${index + 1}/$repetitions · 同一站点与关键词第一页")
                val text = spider.searchContent(keyword, false, "1")
                require(text.toByteArray().size <= 1024 * 1024) { "搜索响应超限" }
                val shape = JSONObject().put("attempt", index + 1).put("bytes", text.toByteArray(Charsets.UTF_8).size)
                    .put("sha256", hash(text.toByteArray(Charsets.UTF_8))).put("blank", text.isBlank())
                    .put("firstNonWhitespaceCode", text.firstOrNull { !it.isWhitespace() }?.code ?: JSONObject.NULL)
                File(context.filesDir, "search-return.json").writeText(shape.toString(2))
                if (text.isNotBlank()) {
                    allBlank = false
                    stage("解析搜索返回 ${index + 1}")
                    val result = JSONObject(text)
                    require(result.has("list") && (result.isNull("list") || result.optJSONArray("list") != null)) { "搜索返回缺少有效列表，不能视为搜索成功" }
                    val list = result.optJSONArray("list")
                    shape.put("listCount", list?.length() ?: 0)
                    if (list != null) for (i in 0 until minOf(list.length(), 20)) {
                        titles.put(list.optJSONObject(i)?.optString("vod_name").orEmpty())
                        list.optJSONObject(i)?.let(candidates::put)
                    }
                }
                attempts.put(shape)
            }
            val evidence = searchEvidence(titles, keyword)
            val playback = afterSearch?.invoke(spider, candidates)
            return JSONObject().put("status", if (allBlank) "returned-empty" else "passed").put("runtimeSha256", prepared.sha256)
                .put("configSha256", prepared.site.configHash).put("siteClass", prepared.site.className).put("siteKey", prepared.site.key)
                .put("api", Build.VERSION.SDK_INT).put("processAbi", processAbi).put("pageSize", pageSize).put("nativeLibraries", nativeRows)
                .put("packageInitInvoked", packageInit)
                .put("homeClassCount", homeClasses)
                .put("attempts", attempts).put("returnShape", attempts.getJSONObject(attempts.length() - 1)).put("titles", titles)
                .put("searchEvidence", evidence).put("hasSearchResults", evidence.getBoolean("hasSearchResults"))
                .put("searchMatched", evidence.getBoolean("exactKeywordTitleMatched"))
                .put("playbackVerified", playback?.optBoolean("videoRendered") == true).put("playbackProbe", playback)
        } finally {
            try { stage("释放站点"); spider.destroy() } finally { probe?.close() }
        }
    }
}
