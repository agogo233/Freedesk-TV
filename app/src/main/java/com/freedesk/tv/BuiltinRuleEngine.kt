package com.freedesk.tv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder

/**
 * 宿主内置免 Jar 轻量规则引擎（纯 Kotlin + Jsoup，零外部字节码执行风险，免动态审批直开）。
 *
 * 覆盖社区最常见的三类免 Jar 站点：
 * 1. `csp_Push` / `csp_PushAgent`（直链推送点播）
 * 2. `csp_AppV3` / `csp_AppYsV2`（标准影视 App JSON REST 接口）
 * 3. `csp_XBPQ` / `csp_XYQHiker`（声明式 HTML + 正则/Jsoup 规则站点）
 */
internal object BuiltinRuleEngine {
    private val BUILTIN_APIS = setOf(
        "csp_xbpq",
        "csp_xyqhiker",
        "csp_appv3",
        "csp_appysv2",
        "csp_push",
        "csp_pushagent",
    )

    fun isBuiltinSupported(source: Source): Boolean {
        if (source.kind != 3) return false
        return source.url.trim().lowercase() in BUILTIN_APIS
    }

    /** 仅当站点未审批外部 Jar 时由宿主内置引擎接管（若用户已手动审核并绑定外部 Jar，优先走原外部 Jar 保持完全兼容）。 */
    fun shouldHandle(source: Source): Boolean =
        isBuiltinSupported(source) && !source.runtimeApproved

    suspend fun page(
        source: Source,
        category: String = "",
        page: Int = 1,
        query: String = "",
        detail: String = "",
    ): CatalogPage = withContext(Dispatchers.IO) {
        val api = source.url.trim().lowercase()
        when (api) {
            "csp_push", "csp_pushagent" -> handlePush(source, query, detail)
            "csp_appv3", "csp_appysv2" -> handleAppV3(source, category, page, query, detail)
            "csp_xbpq", "csp_xyqhiker" -> handleXbpq(source, category, page, query, detail)
            else -> error("未支持的内置规则类型：$api")
        }
    }

    suspend fun resolvePlay(source: Source, flag: String, id: String): Pair<String, Map<String, String>> =
        withContext(Dispatchers.IO) {
            val cleanId = id.trim()
            val api = source.url.trim().lowercase()
            if (cleanId.startsWith("http://", true) || cleanId.startsWith("https://", true)) {
                val headers = if (api == "csp_xbpq" || api == "csp_xyqhiker") {
                    runCatching { parseHeaders(loadRuleJson(source).optString("请求头")) }.getOrDefault(emptyMap())
                } else emptyMap()
                return@withContext cleanId to (source.headers + headers)
            }
            if (api == "csp_xbpq" || api == "csp_xyqhiker") {
                val rule = loadRuleJson(source)
                val base = rule.optString("主页url")
                val headers = source.headers + parseHeaders(rule.optString("请求头"))
                val absUrl = resolveAbsoluteUrl(cleanId, base)
                val html = fetchText(absUrl, headers)
                val direct = extractVideoUrlFromHtml(html) ?: absUrl
                return@withContext direct to headers
            }
            cleanId to source.headers
        }

    // =========================================================================
    // 1. Push / PushAgent（直链推送点播）
    // =========================================================================
    internal fun handlePush(source: Source, query: String, detail: String): CatalogPage {
        val target = detail.ifBlank { query }.trim()
        if (target.isBlank()) {
            return CatalogPage(
                categories = listOf(Category("push", "推送直链")),
                media = emptyList(),
                page = 1,
                pageCount = 1,
                categoriesProvided = true,
                notice = "在搜索框粘贴 http(s) 视频链接或“片名\$链接”即可直播",
            )
        }
        val (title, url) = if ('$' in target) {
            target.substringBefore('$').trim().ifBlank { "推送视频" } to target.substringAfter('$').trim()
        } else {
            (target.substringBefore('?').substringAfterLast('/').ifBlank { "推送视频" }) to target
        }
        val media = Media(
            id = stableId(source.id, url),
            sourceId = source.id,
            remoteId = url,
            title = title,
            remark = "直链推送",
            lines = listOf(PlayLine("直连推送", listOf(Episode("立即播放", url)))),
        )
        return CatalogPage(emptyList(), listOf(media), 1, 1)
    }

    // =========================================================================
    // 2. AppV3 / AppYsV2（影视 App JSON API）
    // =========================================================================
    private fun handleAppV3(
        source: Source,
        category: String,
        page: Int,
        query: String,
        detail: String,
    ): CatalogPage {
        val ext = extractExtString(source)
        require(ext.startsWith("http://", true) || ext.startsWith("https://", true)) {
            "${source.name}：缺少有效的 AppV3 接口地址"
        }
        val base = ext.trimEnd('/')
        val headers = source.headers + mapOf("User-Agent" to "okhttp/4.12.0")

        if (detail.isNotBlank()) {
            val url = "$base/video_detail?id=${URLEncoder.encode(detail, "UTF-8")}"
            val raw = fetchText(url, headers)
            val root = JSONObject(raw)
            val data = root.optJSONObject("data") ?: root
            val vod = data.optJSONObject("vod_info") ?: data
            val lines = mutableListOf<PlayLine>()
            val urlWithPlay = vod.optJSONArray("vod_url_with_player")
            if (urlWithPlay != null && urlWithPlay.length() > 0) {
                for (i in 0 until urlWithPlay.length()) {
                    val row = urlWithPlay.optJSONObject(i) ?: continue
                    val lineName = row.optString("name", row.optString("code", "线路 ${i + 1}"))
                    val eps = parseEpisodeList(row.optString("url"))
                    if (eps.isNotEmpty()) lines += PlayLine(lineName, eps)
                }
            } else {
                val from = vod.optString("vod_play_from").split("$$$")
                val urls = vod.optString("vod_play_url").split("$$$")
                urls.forEachIndexed { idx, block ->
                    val eps = parseEpisodeList(block)
                    if (eps.isNotEmpty()) lines += PlayLine(from.getOrNull(idx)?.ifBlank { null } ?: "线路 ${idx + 1}", eps)
                }
            }
            val media = Media(
                id = stableId(source.id, detail),
                sourceId = source.id,
                remoteId = detail,
                title = vod.optString("vod_name", "未命名"),
                poster = vod.optString("vod_pic"),
                summary = CatalogParser.summaryText(vod.optString("vod_content").ifBlank { vod.optString("vod_blurb") }),
                remark = vod.optString("vod_remarks"),
                lines = lines,
            )
            return CatalogPage(emptyList(), listOf(media), 1, 1)
        }

        if (query.isNotBlank()) {
            val url = "$base/search?text=${URLEncoder.encode(query, "UTF-8")}&pg=$page"
            val root = JSONObject(fetchText(url, headers))
            val list = root.optJSONArray("list") ?: root.optJSONArray("data") ?: JSONArray()
            return CatalogPage(emptyList(), parseVodArray(list, source.id), page, page, pageCountKnown = false)
        }

        if (category.isBlank()) {
            val navJson = runCatching { JSONObject(fetchText("$base/nav", headers)) }.getOrNull()
            val navArr = navJson?.optJSONArray("list") ?: navJson?.optJSONArray("data") ?: JSONArray()
            val categories = mutableListOf<Category>()
            for (i in 0 until navArr.length()) {
                val obj = navArr.optJSONObject(i) ?: continue
                val id = obj.optString("type_id").ifBlank { obj.optString("id") }
                val name = obj.optString("type_name").ifBlank { obj.optString("name") }
                if (id.isNotBlank() && name.isNotBlank()) categories += Category(id, name)
            }
            val firstTid = categories.firstOrNull()?.id.orEmpty()
            val media = if (firstTid.isNotBlank()) {
                runCatching {
                    val vRoot = JSONObject(fetchText("$base/video?tid=$firstTid&pg=1", headers))
                    parseVodArray(vRoot.optJSONArray("list") ?: vRoot.optJSONArray("data") ?: JSONArray(), source.id)
                }.getOrDefault(emptyList())
            } else emptyList()
            return CatalogPage(categories, media, 1, 1, categoriesProvided = categories.isNotEmpty(), pageCountKnown = false)
        }

        val url = "$base/video?tid=${URLEncoder.encode(category, "UTF-8")}&pg=$page"
        val root = JSONObject(fetchText(url, headers))
        val list = root.optJSONArray("list") ?: root.optJSONArray("data") ?: JSONArray()
        val pageCount = root.optInt("pagecount", page).coerceAtLeast(page)
        return CatalogPage(emptyList(), parseVodArray(list, source.id), page, pageCount, pageCountKnown = root.has("pagecount"))
    }

    // =========================================================================
    // 3. XBPQ / XYQHiker（声明式 HTML 规则引擎）
    // =========================================================================
    private fun handleXbpq(
        source: Source,
        category: String,
        page: Int,
        query: String,
        detail: String,
    ): CatalogPage {
        val rule = loadRuleJson(source)
        val homeUrl = rule.optString("主页url")
        val headers = source.headers + parseHeaders(rule.optString("请求头"))
        val categories = parseXbpqCategories(rule)

        if (detail.isNotBlank()) {
            val detailUrl = resolveAbsoluteUrl(detail, homeUrl)
            val html = fetchText(detailUrl, headers)
            val doc = Jsoup.parse(html, detailUrl)
            val playBlocks = extractXbpqBlocks(html, rule.optString("播放数组"))
            val listRule = rule.optString("播放列表").ifBlank { "<a&&/a>" }
            val titleRule = rule.optString("播放标题").ifBlank { ">&&<" }
            val linkRule = rule.optString("播放链接").ifBlank { "href=\"&&\"" }
            val linkPrefix = rule.optString("播放链接前缀")
            val linkSuffix = rule.optString("播放链接后缀")
            val lines = mutableListOf<PlayLine>()
            playBlocks.forEachIndexed { idx, block ->
                val epItems = extractXbpqBlocks(block, listRule)
                val eps = epItems.mapNotNull { item ->
                    val epTitle = extractXbpqField(item, titleRule).ifBlank { "第${lines.size + 1}集" }
                    val rawLink = extractXbpqField(item, linkRule)
                    if (rawLink.isBlank()) null
                    else Episode(epTitle, resolveAbsoluteUrl(linkPrefix + rawLink + linkSuffix, homeUrl))
                }
                if (eps.isNotEmpty()) lines += PlayLine("线路 ${idx + 1}", eps)
            }
            val title = extractXbpqField(html, rule.optString("标题")).ifBlank { doc.title().ifBlank { "详情" } }
            val summary = CatalogParser.summaryText(extractXbpqField(html, rule.optString("简介")))
            val media = Media(
                id = stableId(source.id, detail),
                sourceId = source.id,
                remoteId = detail,
                title = title,
                summary = summary,
                lines = lines,
            )
            return CatalogPage(emptyList(), listOf(media), 1, 1)
        }

        val targetUrl = when {
            query.isNotBlank() -> {
                val template = rule.optString("搜索url")
                require(template.isNotBlank()) { "${source.name} 未配置搜索规则" }
                template
                    .replace("{wd}", URLEncoder.encode(query, "UTF-8"))
                    .replace("{pg}", page.toString())
            }
            category.isNotBlank() -> {
                val template = rule.optString("分类url").ifBlank { homeUrl }
                template
                    .replace("{cateId}", category)
                    .replace("{catePg}", page.toString())
                    .replace("{area}", "")
                    .replace("{by}", "")
                    .replace("{class}", "")
                    .replace("{lang}", "")
                    .replace("{letter}", "")
                    .replace("{year}", "")
                    .replace(Regex("\\[.*?\\]"), "")
            }
            else -> homeUrl
        }
        require(targetUrl.startsWith("http://", true) || targetUrl.startsWith("https://", true)) {
            "${source.name} 规则缺少有效地址"
        }

        val html = fetchText(targetUrl, headers)
        val arrayRule = if (query.isNotBlank()) rule.optString("搜索数组").ifBlank { rule.optString("数组") } else rule.optString("数组")
        val media = parseXbpqMediaList(html, targetUrl, source.id, rule, arrayRule)
        return CatalogPage(
            categories = if (category.isBlank() && query.isBlank()) categories else emptyList(),
            media = media,
            page = page,
            pageCount = page,
            categoriesProvided = category.isBlank() && query.isBlank() && categories.isNotEmpty(),
            pageCountKnown = false,
        )
    }

    internal fun parseXbpqCategories(rule: JSONObject): List<Category> {
        val raw = rule.optString("分类").trim()
        if (raw.isEmpty()) return emptyList()
        return raw.split('#').mapNotNull { entry ->
            val parts = entry.split('$')
            if (parts.size >= 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                Category(parts[1].trim(), parts[0].trim())
            } else null
        }
    }

    internal fun parseXbpqMediaList(
        html: String,
        baseUrl: String,
        sourceId: String,
        rule: JSONObject,
        arrayRule: String,
    ): List<Media> {
        val blocks = extractXbpqBlocks(html, arrayRule)
        val titleRule = rule.optString("标题").ifBlank { "title=\"&&\"" }
        val picRule = rule.optString("图片").ifBlank { "data-original=\"&&\"||src=\"&&\"" }
        val subRule = rule.optString("副标题")
        val linkRule = rule.optString("链接").ifBlank { "href=\"&&\"" }
        val linkPrefix = rule.optString("链接前缀")
        val linkSuffix = rule.optString("链接后缀")

        return blocks.mapNotNull { block ->
            val title = extractXbpqField(block, titleRule)
            val link = extractXbpqField(block, linkRule)
            if (title.isBlank() || link.isBlank()) null
            else {
                val absLink = resolveAbsoluteUrl(linkPrefix + link + linkSuffix, baseUrl)
                val rawPic = extractXbpqField(block, picRule)
                val pic = if (rawPic.isNotBlank()) resolveAbsoluteUrl(rawPic, baseUrl) else ""
                Media(
                    id = stableId(sourceId, absLink),
                    sourceId = sourceId,
                    remoteId = absLink,
                    title = title,
                    poster = pic,
                    remark = extractXbpqField(block, subRule),
                )
            }
        }
    }

    /** 解析 XBPQ 经典 `prefix&&suffix` 多段截取语法（支持 `||` 候选规则）。 */
    internal fun extractXbpqBlocks(text: String, rule: String): List<String> {
        if (text.isBlank() || rule.isBlank()) return emptyList()
        for (branch in rule.split("||")) {
            val clean = branch.trim()
            if ("&&" !in clean) continue
            val startToken = clean.substringBefore("&&")
            val endToken = clean.substringAfter("&&")
            if (startToken.isEmpty() || endToken.isEmpty()) continue
            val out = mutableListOf<String>()
            var pos = 0
            while (pos < text.length && out.size < 200) {
                val s = text.indexOf(startToken, pos)
                if (s < 0) break
                val bodyStart = s + startToken.length
                val e = text.indexOf(endToken, bodyStart)
                if (e < 0) break
                out += text.substring(bodyStart, e)
                pos = e + endToken.length
            }
            if (out.isNotEmpty()) return out
        }
        return emptyList()
    }

    internal fun extractXbpqField(text: String, rule: String): String {
        if (text.isBlank() || rule.isBlank()) return ""
        val first = extractXbpqBlocks(text, rule).firstOrNull().orEmpty()
        return Jsoup.parse(first).text().trim()
    }

    private fun extractVideoUrlFromHtml(html: String): String? {
        val m = Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|flv)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE).find(html)
        return m?.value?.replace("\\/", "/")
    }

    private fun loadRuleJson(source: Source): JSONObject {
        val ext = extractExtString(source)
        if (ext.startsWith("{")) return JSONObject(ext)
        if (ext.startsWith("http://", true) || ext.startsWith("https://", true)) {
            return JSONObject(fetchText(ext, source.headers))
        }
        return JSONObject()
    }

    private fun extractExtString(source: Source): String {
        val cfg = runCatching { JSONObject(source.siteConfig.ifBlank { "{}" }) }.getOrNull() ?: return ""
        val ext = cfg.opt("ext") ?: return ""
        if (ext == JSONObject.NULL) return ""
        return when (ext) {
            is JSONObject -> ext.toString()
            else -> resolveExtendRelativeUrls(ext.toString(), source.configBase.ifBlank { source.origin })
        }
    }

    private fun parseHeaders(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val out = linkedMapOf<String, String>()
        raw.split('#', '\n').forEach { entry ->
            val idx = entry.indexOf('$').takeIf { it > 0 } ?: entry.indexOf(':')
            if (idx > 0) {
                val k = entry.substring(0, idx).trim()
                val v = entry.substring(idx + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
            }
        }
        return out
    }

    private fun parseEpisodeList(raw: String): List<Episode> =
        raw.split('#').mapNotNull { entry ->
            val clean = entry.trim()
            if (clean.isEmpty()) null
            else if ('$' in clean) {
                val name = clean.substringBefore('$').trim().ifBlank { "正片" }
                val url = clean.substringAfter('$').trim()
                if (url.isNotBlank()) Episode(name, url) else null
            } else Episode("正片", clean)
        }

    private fun parseVodArray(arr: JSONArray, sourceId: String): List<Media> {
        val out = mutableListOf<Media>()
        for (i in 0 until minOf(arr.length(), 200)) {
            val o = arr.optJSONObject(i) ?: continue
            val rid = o.optString("vod_id").ifBlank { o.optString("id") }
            val title = o.optString("vod_name").ifBlank { o.optString("name") }
            if (rid.isBlank() || title.isBlank()) continue
            out += Media(
                id = stableId(sourceId, rid),
                sourceId = sourceId,
                remoteId = rid,
                title = title,
                poster = o.optString("vod_pic").ifBlank { o.optString("pic") },
                remark = o.optString("vod_remarks").ifBlank { o.optString("remarks") },
            )
        }
        return out
    }

    private fun resolveAbsoluteUrl(href: String, base: String): String {
        val clean = href.trim()
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) return clean
        return runCatching { URI(base).resolve(clean).toASCIIString() }.getOrDefault(clean)
    }

    private fun fetchText(url: String, headers: Map<String, String>): String {
        val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
        headers.forEach { (k, v) -> req.header(k, v) }
        HostHttp.catalog.newCall(req.build()).execute().use { resp ->
            require(resp.isSuccessful) { "HTTP ${resp.code}" }
            return resp.body?.byteStream()?.use { it.readBytesBounded(2 * 1024 * 1024).toString(Charsets.UTF_8) }.orEmpty()
        }
    }
}
