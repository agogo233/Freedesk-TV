package com.freedesk.tv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.util.zip.InflaterInputStream

data class DanmakuItem(
    val timeMs: Long,
    val text: String,
    val mode: Int = 1,
    val colorRgb: Int = 0xFFFFFF,
) {
    val isSpecial: Boolean get() = mode == 4 || mode == 5 || (colorRgb != 0xFFFFFF && colorRgb != 0x000000)
}

internal enum class DanmakuArea(val key: String, val label: String, val heightFraction: Float) {
    TOP_QUARTER("TOP_QUARTER", "顶部 1/4", 0.26f),
    TOP_HALF("TOP_HALF", "上半屏 1/2", 0.50f),
    FULL("FULL", "全屏", 0.82f),
    ;

    companion object {
        fun fromKey(key: String?): DanmakuArea =
            entries.firstOrNull { it.key.equals(key, true) } ?: TOP_QUARTER
    }
}

/** 纯 Kotlin 弹幕解析器（零正则单遍流式扫描，支持 Bilibili / 弹弹 XML、爱奇艺 bullet XML、腾讯 barrage JSON 与常见社区 JSON，可单测）。 */
internal object DanmakuParser {
    private fun isEmojiTokenChar(c: Char): Boolean =
        (c in '\u4e00'..'\u9fa5') || (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '_'

    /** 清理爱奇艺/腾讯常见 [捂脸]/[狗头]/[色] 等文字表情码并规范空白（单遍零正则扫描，零中间字符串）。 */
    fun cleanDanmakuText(raw: String): String {
        val len = raw.length
        if (len == 0) return ""
        val sb = StringBuilder(len)
        var i = 0
        var lastWasSpace = true // 忽略前导空白
        while (i < len) {
            val c = raw[i]
            if (c == '[') {
                // 匹配 1..6 个汉字/字母/数字/下划线后紧跟 ']'
                var j = i + 1
                var count = 0
                while (j < len && count < 6 && isEmojiTokenChar(raw[j])) {
                    j++
                    count++
                }
                if (count in 1..6 && j < len && raw[j] == ']') {
                    i = j + 1
                    continue
                }
            }
            if (c.isWhitespace()) {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
            } else {
                sb.append(c)
                lastWasSpace = false
            }
            i++
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    fun parseAuto(raw: String): List<DanmakuItem> {
        val trimmed = raw.removePrefix("\uFEFF").trimStart()
        if (trimmed.isEmpty()) return emptyList()
        return when {
            trimmed.startsWith("<") -> {
                if (trimmed.contains("<bulletInfo>", ignoreCase = true)) parseIqiyiXml(trimmed)
                else parseXml(trimmed)
            }
            trimmed.contains("\"barrage_list\"") -> parseTencentSegmentJson(trimmed)
            else -> parseJson(trimmed)
        }
    }

    /** 无回溯单遍扫描 Bilibili / 弹弹 XML（<d p="sec,mode,size,color,...">text</d>），零 Regex 与零 split 数组分配。 */
    fun parseXml(xml: String): List<DanmakuItem> {
        val out = ArrayList<DanmakuItem>(256)
        val len = xml.length
        var pos = 0
        while (pos < len && out.size < 8_000) {
            val tagStart = xml.indexOf('<', pos)
            if (tagStart < 0 || tagStart + 4 >= len) break
            val ch = xml[tagStart + 1]
            if ((ch != 'd' && ch != 'D') || !xml[tagStart + 2].isWhitespace()) {
                pos = tagStart + 1
                continue
            }
            val tagEnd = xml.indexOf('>', tagStart + 3)
            if (tagEnd < 0) break
            val closeStart = xml.indexOf("</d>", tagEnd + 1, ignoreCase = true)
            if (closeStart < 0) break
            pos = closeStart + 4

            // 在 [tagStart+3, tagEnd) 中定位 p="..."
            var pIdx = xml.indexOf("p=\"", tagStart + 2, ignoreCase = true)
            if (pIdx < 0 || pIdx >= tagEnd) {
                // 兼容单引号或 p = "..." 稀疏格式
                pIdx = xml.indexOf("p=", tagStart + 2, ignoreCase = true)
                if (pIdx < 0 || pIdx >= tagEnd) continue
                var q = pIdx + 2
                while (q < tagEnd && xml[q].isWhitespace()) q++
                if (q >= tagEnd || (xml[q] != '"' && xml[q] != '\'')) continue
                val quote = xml[q]
                val pStart = q + 1
                val pEnd = xml.indexOf(quote, pStart)
                if (pEnd < 0 || pEnd >= tagEnd) continue
                parseDTag(xml, pStart, pEnd, tagEnd + 1, closeStart, out)
            } else {
                val pStart = pIdx + 3
                val pEnd = xml.indexOf('"', pStart)
                if (pEnd < 0 || pEnd >= tagEnd) continue
                parseDTag(xml, pStart, pEnd, tagEnd + 1, closeStart, out)
            }
        }
        return out.sortedBy { it.timeMs }
    }

    private fun parseDTag(
        xml: String,
        pStart: Int,
        pEnd: Int,
        bodyStart: Int,
        bodyEnd: Int,
        out: ArrayList<DanmakuItem>,
    ) {
        // 提取逗号分隔的第 0 (sec)、1 (mode)、3 (color) 字段，不调用 split(',')
        val c1 = indexOfCharInRange(xml, ',', pStart, pEnd)
        val secStr = xml.substring(pStart, if (c1 >= 0) c1 else pEnd).trim()
        val sec = secStr.toDoubleOrNull() ?: return
        if (sec < 0.0) return

        var mode = 1
        var color = 0xFFFFFF
        if (c1 >= 0) {
            val c2 = indexOfCharInRange(xml, ',', c1 + 1, pEnd)
            mode = xml.substring(c1 + 1, if (c2 >= 0) c2 else pEnd).trim().toIntOrNull() ?: 1
            if (c2 >= 0) {
                val c3 = indexOfCharInRange(xml, ',', c2 + 1, pEnd)
                if (c3 >= 0) {
                    val c4 = indexOfCharInRange(xml, ',', c3 + 1, pEnd)
                    color = xml.substring(c3 + 1, if (c4 >= 0) c4 else pEnd).trim().toIntOrNull()?.and(0xFFFFFF) ?: 0xFFFFFF
                }
            }
        }
        if (bodyEnd <= bodyStart) return
        val rawBody = xml.substring(bodyStart, bodyEnd)
        val decoded = if ('&' in rawBody) decodeXmlEntities(rawBody) else rawBody
        val text = cleanDanmakuText(decoded)
        if (text.isNotEmpty()) {
            out += DanmakuItem((sec * 1000.0).toLong(), text.take(80), mode, color)
        }
    }

    private fun indexOfCharInRange(s: String, ch: Char, start: Int, end: Int): Int {
        for (i in start until end) {
            if (s[i] == ch) return i
        }
        return -1
    }

    private fun extractSimpleTag(s: String, from: Int, limit: Int, openTag: String, closeTag: String): String? {
        val openIdx = s.indexOf(openTag, from, ignoreCase = true)
        if (openIdx < 0 || openIdx >= limit) return null
        val bodyStart = openIdx + openTag.length
        val closeIdx = s.indexOf(closeTag, bodyStart, ignoreCase = true)
        if (closeIdx < 0 || closeIdx > limit) return null
        return s.substring(bodyStart, closeIdx)
    }

    /** 无回溯单遍扫描爱奇艺 bulletInfo XML。 */
    fun parseIqiyiXml(xml: String, maxPerSegment: Int = 300): List<DanmakuItem> {
        val raw = ArrayList<DanmakuItem>(256)
        val len = xml.length
        var pos = 0
        while (pos < len) {
            val start = xml.indexOf("<bulletInfo>", pos, ignoreCase = true)
            if (start < 0) break
            val blockStart = start + 12
            val end = xml.indexOf("</bulletInfo>", blockStart, ignoreCase = true)
            if (end < 0) break
            pos = end + 13

            val contentRaw = extractSimpleTag(xml, blockStart, end, "<content>", "</content>") ?: continue
            val decoded = if ('&' in contentRaw) decodeXmlEntities(contentRaw) else contentRaw
            val text = cleanDanmakuText(decoded)
            if (text.isEmpty()) continue
            val sec = extractSimpleTag(xml, blockStart, end, "<showTime>", "</showTime>")?.trim()?.toDoubleOrNull() ?: continue
            if (sec < 0.0) continue
            val colorHex = extractSimpleTag(xml, blockStart, end, "<color>", "</color>")?.trim()
            val color = if (colorHex != null && colorHex.length == 6) colorHex.toIntOrNull(16)?.and(0xFFFFFF) ?: 0xFFFFFF else 0xFFFFFF
            val posVal = extractSimpleTag(xml, blockStart, end, "<position>", "</position>")?.trim()?.toIntOrNull() ?: 0
            val mode = when (posVal) {
                1 -> 5
                2 -> 4
                else -> 1
            }
            raw += DanmakuItem((sec * 1000.0).toLong(), text.take(80), mode, color)
        }
        val sorted = raw.sortedBy { it.timeMs }
        return downsampleEvenly(sorted, maxPerSegment)
    }

    fun parseTencentSegmentJson(jsonText: String, maxPerSegment: Int = 160): List<DanmakuItem> {
        val raw = ArrayList<DanmakuItem>(160)
        runCatching {
            val root = JSONObject(jsonText)
            val list = root.optJSONArray("barrage_list") ?: return@runCatching
            for (i in 0 until list.length()) {
                val obj = list.optJSONObject(i) ?: continue
                val text = cleanDanmakuText(obj.optString("content"))
                if (text.isEmpty()) continue
                val timeMs = obj.optString("time_offset").toLongOrNull() ?: obj.optLong("time_offset", -1L)
                if (timeMs < 0L) continue
                var color = 0xFFFFFF
                var mode = 1
                val styleStr = obj.optString("content_style").trim()
                if (styleStr.startsWith("{")) {
                    runCatching {
                        val style = JSONObject(styleStr)
                        val hex = style.optString("color").trim().removePrefix("#")
                        if (hex.length == 6) color = hex.toIntOrNull(16)?.and(0xFFFFFF) ?: 0xFFFFFF
                        val pos = style.optInt("position", 0)
                        if (pos == 2) mode = 5 else if (pos == 3) mode = 4
                    }
                }
                raw += DanmakuItem(timeMs, text.take(80), mode, color)
            }
        }
        val sorted = raw.sortedBy { it.timeMs }
        return downsampleEvenly(sorted, maxPerSegment)
    }

    fun parseJson(jsonText: String): List<DanmakuItem> {
        val out = ArrayList<DanmakuItem>(256)
        runCatching {
            val root = JSONObject(jsonText)
            val comments = root.optJSONArray("comments")
            if (comments != null) {
                for (i in 0 until minOf(comments.length(), 8_000)) {
                    val obj = comments.optJSONObject(i) ?: continue
                    val p = obj.optString("p").split(',')
                    val sec = p.getOrNull(0)?.toDoubleOrNull() ?: continue
                    val mode = p.getOrNull(1)?.toIntOrNull() ?: 1
                    val color = p.getOrNull(2)?.toIntOrNull()?.and(0xFFFFFF) ?: 0xFFFFFF
                    val text = cleanDanmakuText(obj.optString("m"))
                    if (text.isNotEmpty() && sec >= 0.0) {
                        out += DanmakuItem((sec * 1000.0).toLong(), text.take(80), mode, color)
                    }
                }
            }
            val danmuku = root.optJSONArray("danmuku") ?: root.optJSONArray("data")
            if (out.isEmpty() && danmuku != null) {
                for (i in 0 until minOf(danmuku.length(), 8_000)) {
                    val arr = danmuku.optJSONArray(i) ?: continue
                    val sec = arr.optDouble(0, -1.0)
                    val text = cleanDanmakuText(arr.optString(4).ifBlank { arr.optString(1) })
                    if (sec >= 0.0 && text.isNotEmpty()) {
                        val colorStr = arr.optString(2).trim().removePrefix("#")
                        val color = colorStr.toIntOrNull(16)?.and(0xFFFFFF) ?: 0xFFFFFF
                        out += DanmakuItem((sec * 1000.0).toLong(), text.take(80), 1, color)
                    }
                }
            }
        }
        return out.sortedBy { it.timeMs }
    }

    private fun downsampleEvenly(items: List<DanmakuItem>, limit: Int): List<DanmakuItem> {
        if (limit <= 0 || items.size <= limit) return items
        val out = ArrayList<DanmakuItem>(limit)
        val step = items.size.toDouble() / limit.toDouble()
        for (i in 0 until limit) {
            out += items[(i * step).toInt().coerceIn(0, items.lastIndex)]
        }
        return out
    }

    private val NUMERIC_ENTITY_REGEX = Regex("&#(?:x([0-9a-fA-F]{1,6})|([0-9]{1,7}));")

    private fun decodeXmlEntities(s: String): String {
        val named = s
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
        if (!named.contains("&#")) return named
        return NUMERIC_ENTITY_REGEX.replace(named) { m ->
            val hex = m.groupValues[1]
            val dec = m.groupValues[2]
            val cp = if (hex.isNotEmpty()) hex.toIntOrNull(16) else dec.toIntOrNull(10)
            if (cp != null && cp >= 0x20 && Character.isValidCodePoint(cp) && !Character.isISOControl(cp)) {
                String(Character.toChars(cp))
            } else {
                ""
            }
        }
    }
}

internal object DanmakuRepository {
    private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val HTML_TAG_REGEX = Regex("<[^>]+>")

    data class SearchResult(
        val items: List<DanmakuItem>,
        val label: String,
    )

    suspend fun loadByUrl(url: String): SearchResult = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", DESKTOP_UA).build()
        val text = HostHttp.catalog.newCall(req).execute().use { resp ->
            require(resp.isSuccessful) { "弹幕接口返回 HTTP ${resp.code}" }
            resp.body?.byteStream()?.use { it.readBytesBounded(2 * 1024 * 1024).toString(Charsets.UTF_8) }.orEmpty()
        }
        val items = DanmakuParser.parseAuto(text)
        SearchResult(items, if (items.isNotEmpty()) "源内弹幕（${items.size} 条）" else "源内弹幕为空")
    }

    /**
     * 免鉴权多渠道弹幕检索：
     * 1. 若播放接口已自带弹幕地址（danmakuUrl），最优先直连拉取；
     * 2. 自动检索爱奇艺公开弹幕库（覆盖院线电影与电视剧，zlib XML 分片并发拉取）；
     * 3. 爱奇艺未命中时自动检索腾讯视频公开弹幕库（覆盖国漫、独播剧与电影）。
     */
    suspend fun searchByTitle(
        rawTitle: String,
        episodeName: String,
        durationMs: Long = 0L,
        embeddedDanmakuUrl: String = "",
    ): SearchResult = withContext(Dispatchers.IO) {
        if (embeddedDanmakuUrl.startsWith("http://", true) || embeddedDanmakuUrl.startsWith("https://", true)) {
            val embedded = runCatching { loadByUrl(embeddedDanmakuUrl) }.getOrNull()
            if (embedded != null && embedded.items.isNotEmpty()) {
                runCatching { android.util.Log.i("FreedeskDanmaku", "hit embedded count=${embedded.items.size}") }
                return@withContext embedded
            }
        }
        val title = SourceSearchScheduler.normalizeMediaTitle(rawTitle)
        if (title.isBlank()) return@withContext SearchResult(emptyList(), "片名为空")
        val epNum = SourceSearchScheduler.extractEpisodeNumber(episodeName)

        val iqiyi = runCatching { searchIqiyiDanmaku(title, epNum, durationMs) }.getOrNull()
        if (iqiyi != null && iqiyi.items.isNotEmpty()) {
            runCatching { android.util.Log.i("FreedeskDanmaku", "hit iqiyi title=$title ep=$epNum count=${iqiyi.items.size}") }
            return@withContext iqiyi
        }

        val tencent = runCatching { searchTencentDanmaku(title, epNum) }.getOrNull()
        if (tencent != null && tencent.items.isNotEmpty()) {
            runCatching { android.util.Log.i("FreedeskDanmaku", "hit tencent title=$title ep=$epNum count=${tencent.items.size}") }
            return@withContext tencent
        }

        runCatching { android.util.Log.i("FreedeskDanmaku", "miss title=$title ep=$epNum") }
        SearchResult(emptyList(), "未找到「$title」的公开弹幕")
    }

    private fun titleMatches(candidateRaw: String, targetNorm: String): Boolean {
        val clean = HTML_TAG_REGEX.replace(candidateRaw, "").trim()
        val norm = SourceSearchScheduler.normalizeMediaTitle(clean)
        if (norm.isEmpty() || targetNorm.isEmpty()) return false
        if (norm.equals(targetNorm, ignoreCase = true)) return true
        // 避免将短视频解说（标题明显长于片名且含标点）误判为正片
        if (clean.length > targetNorm.length + 8) return false
        return norm.startsWith(targetNorm, ignoreCase = true) || targetNorm.startsWith(norm, ignoreCase = true)
    }

    private suspend fun searchIqiyiDanmaku(title: String, epNum: Int?, durationMs: Long): SearchResult? {
        val searchUrl = "https://mesh.if.iqiyi.com/portal/lw/search/homePageV3?key=${URLEncoder.encode(title, "UTF-8")}&pageNum=1&pageSize=8"
        val body = httpGetText(searchUrl) ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val templates = root.optJSONObject("data")?.optJSONArray("templates") ?: return null

        var tvid = ""
        var matchedLabel = title
        for (i in 0 until templates.length()) {
            val album = templates.optJSONObject(i)?.optJSONObject("albumInfo") ?: continue
            val albumTitle = album.optString("title").trim()
            if (!titleMatches(albumTitle, title)) continue
            val videos = album.optJSONArray("videos")
            if (videos != null && videos.length() > 0) {
                val chosen = if (epNum != null) {
                    (0 until videos.length()).mapNotNull { videos.optJSONObject(it) }
                        .firstOrNull {
                            it.optInt("number", -1) == epNum ||
                                SourceSearchScheduler.extractEpisodeNumber(it.optString("title")) == epNum
                        }
                        ?: videos.optJSONObject((epNum - 1).coerceIn(0, videos.length() - 1))
                } else videos.optJSONObject(0)
                val epId = chosen?.optString("qipuId").orEmpty().ifBlank { chosen?.optLong("qipuId", 0L)?.takeIf { it > 0L }?.toString().orEmpty() }
                if (epId.length >= 6) {
                    tvid = epId
                    val epTitle = chosen?.optString("title").orEmpty().trim()
                    matchedLabel = if (epTitle.isNotBlank()) "爱奇艺 · $epTitle" else "爱奇艺 · $albumTitle"
                    break
                }
            } else {
                val albumId = album.optString("qipuId").ifBlank { album.optLong("qipuId", 0L).takeIf { it > 0L }?.toString().orEmpty() }
                if (albumId.length >= 6) {
                    tvid = albumId
                    matchedLabel = "爱奇艺 · $albumTitle"
                    break
                }
            }
        }
        if (tvid.length < 6) return null

        val segCount = if (durationMs > 60_000L) {
            ((durationMs / 300_000L).toInt() + 1).coerceIn(4, 30)
        } else {
            24
        }
        val d1 = tvid.substring(tvid.length - 4, tvid.length - 2)
        val d2 = tvid.substring(tvid.length - 2)
        val maxPerSeg = (7_200 / segCount).coerceIn(140, 320)
        val gate = Semaphore(4)
        val collected = coroutineScope {
            (1..segCount).map { seg ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val segUrl = "https://cmts.iqiyi.com/bullet/$d1/$d2/${tvid}_300_$seg.z"
                        val compressed = httpGetBytes(segUrl, limit = 512 * 1024) ?: return@withPermit emptyList()
                        val xml = runCatching {
                            InflaterInputStream(ByteArrayInputStream(compressed)).use { it.readBytesBounded(2 * 1024 * 1024).toString(Charsets.UTF_8) }
                        }.getOrNull() ?: return@withPermit emptyList()
                        DanmakuParser.parseIqiyiXml(xml, maxPerSegment = maxPerSeg)
                    }
                }
            }.awaitAll().flatten().sortedBy { it.timeMs }
        }
        if (collected.isEmpty()) return null
        return SearchResult(collected.take(8_000), "$matchedLabel（${collected.size} 条）")
    }

    private suspend fun searchTencentDanmaku(title: String, epNum: Int?): SearchResult? {
        val payload = JSONObject()
            .put("version", "25042201")
            .put("clientType", 1)
            .put("filterValue", "")
            .put("uuid", "12345678-1234-1234-1234-1234567890ab")
            .put("retry", 0)
            .put("query", title)
            .put("pagenum", 0)
            .put("isPrefetch", true)
            .put("pagesize", 10)
            .put("queryFrom", 0)
            .put("searchDatakey", "")
            .put("transInfo", "")
            .put("isneedQc", true)
            .put("preQid", "")
            .put("adClientInfo", "")
            .put("extraInfo", JSONObject().put("isNewMarkLabel", "1").put("multi_terminal_pc", "1"))
            .toString()

        val req = Request.Builder()
            .url("https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.MultiTerminalSearch/MbSearch?vplatform=2")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("User-Agent", DESKTOP_UA)
            .header("Referer", "https://v.qq.com/")
            .header("Origin", "https://v.qq.com")
            .build()
        val body = runCatching {
            HostHttp.catalog.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.byteStream()?.use { it.readBytesBounded(1024 * 1024).toString(Charsets.UTF_8) }
            }
        }.getOrNull() ?: return null

        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: return null
        val candidates = ArrayList<JSONObject>(32)
        data.optJSONArray("areaBoxList")?.let { boxes ->
            for (i in 0 until boxes.length()) {
                boxes.optJSONObject(i)?.optJSONArray("itemList")?.let { list ->
                    for (j in 0 until list.length()) list.optJSONObject(j)?.let { candidates += it }
                }
            }
        }
        data.optJSONObject("normalList")?.optJSONArray("itemList")?.let { list ->
            for (j in 0 until list.length()) list.optJSONObject(j)?.let { candidates += it }
        }

        var vid = ""
        var matchedCid = ""
        var matchedLabel = title
        for (item in candidates) {
            val vi = item.optJSONObject("videoInfo") ?: continue
            val candTitle = HTML_TAG_REGEX.replace(vi.optString("title"), "").trim()
            if (!titleMatches(candTitle, title)) continue
            val cid = item.optJSONObject("doc")?.optString("id").orEmpty().trim()
            val sites = vi.optJSONArray("episodeSites") ?: vi.optJSONArray("firstBlockSites")
            val eps = sites?.optJSONObject(0)?.optJSONArray("episodeInfoList")
            if (eps != null && eps.length() > 0) {
                val epList = (0 until eps.length()).mapNotNull { eps.optJSONObject(it) }
                val chosen = if (epNum != null) {
                    epList.firstOrNull {
                        it.optString("title").trim() == epNum.toString() ||
                            SourceSearchScheduler.extractEpisodeNumber(it.optString("title")) == epNum
                    } ?: if (epNum in 1..epList.size) epList[epNum - 1] else null
                } else epList.firstOrNull()
                if (chosen != null) {
                    val foundVid = chosen.optString("id").trim()
                    if (foundVid.isNotBlank()) {
                        vid = foundVid
                        val epTag = chosen.optString("title").trim()
                        matchedLabel = if (epTag.isNotBlank()) "腾讯视频 · $candTitle 第${epTag}集" else "腾讯视频 · $candTitle"
                        break
                    }
                }
            }
            if (cid.length == 15 && matchedCid.isBlank()) {
                matchedCid = cid
                matchedLabel = "腾讯视频 · $candTitle"
            }
        }

        if (vid.isBlank() && matchedCid.isNotBlank()) {
            vid = resolveTencentVidFromCover(matchedCid, epNum).orEmpty()
        }
        if (vid.isBlank()) return null

        val baseBody = httpGetText("https://dm.video.qq.com/barrage/base/$vid") ?: return null
        val baseObj = runCatching { JSONObject(baseBody) }.getOrNull() ?: return null
        val segIndex = baseObj.optJSONObject("segment_index") ?: return null
        val segNames = segIndex.keys().asSequence()
            .mapNotNull { k ->
                val startMs = k.toLongOrNull() ?: return@mapNotNull null
                val name = segIndex.optJSONObject(k)?.optString("segment_name").orEmpty().trim()
                if (name.isBlank()) null else startMs to name
            }
            .sortedBy { it.first }
            .map { it.second }
            .toList()
        if (segNames.isEmpty()) return null

        val maxSegs = 40
        val selectedSegs = if (segNames.size <= maxSegs) segNames else {
            val step = segNames.size.toDouble() / maxSegs.toDouble()
            (0 until maxSegs).map { segNames[(it * step).toInt().coerceIn(0, segNames.lastIndex)] }.distinct()
        }
        val maxPerSeg = (6_400 / selectedSegs.size).coerceIn(100, 220)
        val gate = Semaphore(4)
        val collected = coroutineScope {
            selectedSegs.map { segName ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        val segText = httpGetText("https://dm.video.qq.com/barrage/segment/$vid/$segName") ?: return@withPermit emptyList()
                        DanmakuParser.parseTencentSegmentJson(segText, maxPerSegment = maxPerSeg)
                    }
                }
            }.awaitAll().flatten().sortedBy { it.timeMs }
        }
        if (collected.isEmpty()) return null
        return SearchResult(collected.take(8_000), "$matchedLabel（${collected.size} 条）")
    }

    private fun resolveTencentVidFromCover(cid: String, epNum: Int?): String? {
        val html = httpGetText("https://v.qq.com/x/cover/$cid.html") ?: return null
        val idsMatch = Regex(""""video_ids"\s*:\s*\[([^\]]+)\]""").find(html)
        if (idsMatch != null) {
            val vids = Regex(""""([a-zA-Z0-9]{11})"""").findAll(idsMatch.groupValues[1]).map { it.groupValues[1] }.toList()
            if (vids.isNotEmpty()) {
                val idx = ((epNum ?: 1) - 1).coerceIn(0, vids.lastIndex)
                return vids[idx]
            }
        }
        return Regex(""""vid"\s*:\s*"([a-zA-Z0-9]{11})"""").find(html)?.groupValues?.get(1)
    }

    private fun httpGetText(url: String): String? = httpGetBytes(url, limit = 1024 * 1024)?.toString(Charsets.UTF_8)

    private fun httpGetBytes(url: String, limit: Int): ByteArray? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DESKTOP_UA)
            .header("Accept", "*/*")
            .build()
        HostHttp.catalog.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.byteStream()?.use { it.readBytesBounded(limit) }
        }
    }.getOrNull()
}

internal data class PlacedDanmaku(
    val item: DanmakuItem,
    val lane: Int,
    val widthPx: Int,
)

/**
 * 确定性 O(N) 物理防碰撞弹幕排轨（纯函数可单测）：
 * - 同时校验右端入口安全间距（避免入场重叠）与左端防追尾条件（避免长弹幕追上前方短弹幕）；
 * - 高峰满轨时优雅限流丢弃溢出弹幕，确保每条上屏弹幕轨道终生固定且 100% 零文字重叠。
 */
internal fun layoutDanmakuLanes(
    items: List<DanmakuItem>,
    maxLanes: Int,
    boxWidthPx: Int,
    charWidthPx: Float,
    scrollWindowMs: Long,
    filterSpecial: Boolean,
    measureTextPx: ((String) -> Float)? = null,
): List<PlacedDanmaku> {
    if (items.isEmpty() || maxLanes <= 0 || boxWidthPx <= 0 || scrollWindowMs <= 0L) return emptyList()
    val laneTailClearMs = LongArray(maxLanes) { Long.MIN_VALUE }
    val laneExitMs = LongArray(maxLanes) { Long.MIN_VALUE }
    val gapPx = charWidthPx * 2.4f
    val out = ArrayList<PlacedDanmaku>(items.size)
    for (item in items) {
        if (filterSpecial && item.isSpecial) continue
        val measured = measureTextPx?.invoke(item.text) ?: (item.text.length * charWidthPx)
        val widthPx = (measured + charWidthPx * 1.4f).toInt().coerceAtLeast(48)
        val totalDist = (boxWidthPx + widthPx).toFloat()
        val speedPxPerMs = totalDist / scrollWindowMs.toFloat()
        val headReachLeftMs = item.timeMs + (boxWidthPx.toFloat() / speedPxPerMs).toLong()
        var chosenLane = -1
        for (lane in 0 until maxLanes) {
            if (item.timeMs >= laneTailClearMs[lane] && headReachLeftMs >= laneExitMs[lane]) {
                chosenLane = lane
                break
            }
        }
        if (chosenLane < 0) continue
        laneTailClearMs[chosenLane] = item.timeMs + ((widthPx + gapPx) / speedPxPerMs).toLong()
        laneExitMs[chosenLane] = item.timeMs + scrollWindowMs
        out += PlacedDanmaku(item = item, lane = chosenLane, widthPx = widthPx)
    }
    return out
}

/**
 * 60fps 连续弹幕时钟推进（纯函数可单测）：
 * - 正常播放时按 VSync 帧间隔线性推进，避免 ExoPlayer 离散进度回报造成的阶梯顿挫；
 * - 轻微相位偏差（12~350ms）柔性收敛，大幅跳转（快进/快退/起播 > 350ms）即时对齐；
 * - 暂停态瞬间定格。
 */
internal fun stepDanmakuClock(
    currentRenderMs: Double,
    dtMs: Double,
    playerPosMs: Long,
    playing: Boolean,
    playbackSpeed: Float,
): Double {
    val safePlayerMs = playerPosMs.coerceAtLeast(0L).toDouble()
    if (!playing) return safePlayerMs
    val clampedDt = dtMs.coerceIn(0.0, 50.0)
    val speed = playbackSpeed.coerceIn(0.25f, 3.0f).toDouble()
    val predicted = currentRenderMs + clampedDt * speed
    val drift = safePlayerMs - predicted
    return when {
        kotlin.math.abs(drift) > 350.0 -> safePlayerMs
        kotlin.math.abs(drift) > 12.0 -> (predicted + drift * 0.08).coerceAtLeast(0.0)
        else -> predicted.coerceAtLeast(0.0)
    }
}

/**
 * 60fps 零重组原生 Canvas 弹幕浮层：
 * - 关闭态（`!enabled`）或空列表时直接早退，零协程零重绘零内存开销；
 * - 使用 `withFrameNanos` VSync 帧时钟连续外推浮点播放时间，彻底消除离散轮询顿挫；
 * - 单层 `Canvas` + 预分配硬件加速 `android.graphics.Paint`（圆角黑描边+填充）仅在 Draw 阶段读取浮点时钟，
 *   播放期间 Compose 重组与布局次数均为 0，在低算力电视盒子上稳定 60fps 丝滑滚动。
 */
@Composable
internal fun DanmakuOverlay(
    enabled: Boolean,
    items: List<DanmakuItem>,
    playing: Boolean,
    playbackSpeed: Float,
    positionProvider: () -> Long,
    area: DanmakuArea,
    alphaPercent: Int,
    fontSizeSp: Int,
    speedPercent: Int,
    filterSpecial: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!enabled || items.isEmpty()) return

    val density = LocalDensity.current
    var boxWidthPx by remember { mutableIntStateOf(1920) }
    var boxHeightPx by remember { mutableIntStateOf(280) }
    val scrollWindowMs = remember(speedPercent) {
        (11_000L * 100L / speedPercent.coerceIn(60, 180)).coerceIn(5_500L, 18_000L)
    }
    val alphaByte = (alphaPercent.coerceIn(30, 100) * 255 / 100).coerceIn(76, 255)
    val fontSizePx = remember(fontSizeSp, density) {
        with(density) { fontSizeSp.sp.toPx() }.coerceAtLeast(18f)
    }
    val laneHeightPx = remember(fontSizePx) {
        (fontSizePx * 1.56f).toInt().coerceAtLeast(38)
    }
    val charWidthPx = remember(fontSizePx) {
        (fontSizePx * 1.02f).coerceAtLeast(18f)
    }
    val maxLanes = (boxHeightPx / laneHeightPx).coerceIn(2, 12)

    val typeface = remember {
        android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD)
    }
    val fillPaint = remember(fontSizePx, typeface) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = fontSizePx
            this.typeface = typeface
            style = android.graphics.Paint.Style.FILL
        }
    }
    val strokePaint = remember(fontSizePx, typeface, alphaByte) {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = fontSizePx
            this.typeface = typeface
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = (fontSizePx * 0.11f).coerceIn(2.2f, 4.6f)
            strokeJoin = android.graphics.Paint.Join.ROUND
            strokeMiter = 4f
            color = android.graphics.Color.argb((alphaByte * 0.88f).toInt().coerceIn(0, 255), 0, 0, 0)
        }
    }
    val baselineOffsetPx = remember(fillPaint) {
        val fm = fillPaint.fontMetrics
        -fm.ascent + 6f
    }

    val placedItems = remember(items, maxLanes, boxWidthPx, fontSizePx, scrollWindowMs, filterSpecial) {
        layoutDanmakuLanes(
            items = items,
            maxLanes = maxLanes,
            boxWidthPx = boxWidthPx,
            charWidthPx = charWidthPx,
            scrollWindowMs = scrollWindowMs,
            filterSpecial = filterSpecial,
            measureTextPx = { text -> fillPaint.measureText(text) },
        )
    }

    val renderPosMs = remember { mutableDoubleStateOf(positionProvider().coerceAtLeast(0L).toDouble()) }
    val latestPositionProvider by rememberUpdatedState(positionProvider)
    val latestSpeed by rememberUpdatedState(playbackSpeed)

    LaunchedEffect(enabled, playing, items) {
        renderPosMs.doubleValue = latestPositionProvider().coerceAtLeast(0L).toDouble()
        if (!playing) return@LaunchedEffect
        var lastFrameNanos = 0L
        var lastPlayerSampleNanos = 0L
        var cachedPlayerPosMs = latestPositionProvider().coerceAtLeast(0L)
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastFrameNanos == 0L) {
                    lastFrameNanos = frameNanos
                    lastPlayerSampleNanos = frameNanos
                    cachedPlayerPosMs = latestPositionProvider().coerceAtLeast(0L)
                    renderPosMs.doubleValue = cachedPlayerPosMs.toDouble()
                    return@withFrameNanos
                }
                val dtMs = (frameNanos - lastFrameNanos) / 1_000_000.0
                lastFrameNanos = frameNanos
                if (frameNanos - lastPlayerSampleNanos >= 120_000_000L) {
                    cachedPlayerPosMs = latestPositionProvider().coerceAtLeast(0L)
                    lastPlayerSampleNanos = frameNanos
                } else {
                    cachedPlayerPosMs += (dtMs * latestSpeed.coerceIn(0.25f, 3.0f)).toLong()
                }
                renderPosMs.doubleValue = stepDanmakuClock(
                    currentRenderMs = renderPosMs.doubleValue,
                    dtMs = dtMs,
                    playerPosMs = cachedPlayerPosMs,
                    playing = true,
                    playbackSpeed = latestSpeed,
                )
            }
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight(area.heightFraction)
            .clipToBounds()
            .onSizeChanged {
                if (it.width > 0) boxWidthPx = it.width
                if (it.height > 0) boxHeightPx = it.height
            },
    ) {
        val nowMs = renderPosMs.doubleValue
        val winMs = scrollWindowMs.toDouble()
        val minT = (nowMs - winMs).toLong().coerceAtLeast(0L)
        val maxT = nowMs.toLong()
        val startIdx = placedItems.binarySearchBy(minT) { it.item.timeMs }.let { if (it < 0) -(it + 1) else it }
        if (startIdx >= placedItems.size) return@Canvas

        drawIntoCanvas { canvas ->
            val nativeCanvas = canvas.nativeCanvas
            val w = size.width
            var i = startIdx
            var drawn = 0
            while (i < placedItems.size && drawn < 36) {
                val placed = placedItems[i++]
                val item = placed.item
                if (item.timeMs > maxT) break
                val elapsed = nowMs - item.timeMs.toDouble()
                if (elapsed < 0.0 || elapsed > winMs) continue
                val progress = (elapsed / winMs).toFloat()
                val x = w - (w + placed.widthPx.toFloat()) * progress
                val y = 12f + placed.lane * laneHeightPx + baselineOffsetPx
                val rgb = if (item.colorRgb == 0xFFFFFF || item.colorRgb == 0) 0xFFFCF5 else item.colorRgb
                fillPaint.color = (alphaByte shl 24) or (rgb and 0xFFFFFF)
                nativeCanvas.drawText(item.text, x, y, strokePaint)
                nativeCanvas.drawText(item.text, x, y, fillPaint)
                drawn++
            }
        }
    }
}
