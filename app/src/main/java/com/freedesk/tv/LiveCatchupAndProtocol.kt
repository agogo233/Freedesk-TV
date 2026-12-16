package com.freedesk.tv

import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 直播扩展协议（RTMP / RTSP / RTP·UDP udpxy 组播重写）与 M3U EPG 回看模板引擎（纯 Kotlin，API 21+ 兼容）。
 */
internal object LiveCatchupAndProtocol {
    private val LIVE_SCHEMES = setOf("http", "https", "rtmp", "rtmps", "rtsp", "rtsps", "rtp", "udp")
    private val CATCHUP_REGEX = Regex("""catchup="([^"]*)"""", RegexOption.IGNORE_CASE)
    private val CATCHUP_SOURCE_REGEX = Regex("""catchup-source="([^"]*)"""", RegexOption.IGNORE_CASE)
    private val CATCHUP_DAYS_REGEX = Regex("""(?:catchup-days|tvg-rec)="(\d+)"""", RegexOption.IGNORE_CASE)
    private val TEMPLATE_TOKEN = Regex("""\$\{\(([be])\)([^}]+)\}""")

    data class CatchupSpec(
        val mode: String = "",
        val sourceTemplate: String = "",
        val days: Int = 0,
    ) {
        val supported: Boolean
            get() = mode.isNotBlank() || sourceTemplate.isNotBlank() || days > 0
    }

    fun isSupportedLiveScheme(scheme: String?): Boolean =
        scheme?.lowercase(Locale.US) in LIVE_SCHEMES

    fun isMulticastUrl(url: String): Boolean {
        val lower = url.trim().lowercase(Locale.US)
        return lower.startsWith("rtp://") || lower.startsWith("udp://")
    }

    fun isRtmpUrl(url: String): Boolean {
        val lower = url.trim().lowercase(Locale.US)
        return lower.startsWith("rtmp://") || lower.startsWith("rtmps://")
    }

    fun isRtspUrl(url: String): Boolean {
        val lower = url.trim().lowercase(Locale.US)
        return lower.startsWith("rtsp://") || lower.startsWith("rtsps://")
    }

    fun protocolBadge(url: String): String = when {
        isRtmpUrl(url) -> "RTMP"
        isRtspUrl(url) -> "RTSP"
        isMulticastUrl(url) -> "组播"
        url.contains("/rtp/", true) || url.contains("/udp/", true) -> "udpxy 组播"
        url.substringBefore('?').endsWith(".m3u8", true) -> "HLS"
        url.substringBefore('?').endsWith(".flv", true) -> "FLV"
        else -> "HTTP"
    }

    data class ParsedLiveEntry(
        val url: String,
        val label: String = "",
        val headers: Map<String, String> = emptyMap(),
    )

    private val entryHeadersMap = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    fun rememberEntryHeaders(url: String, headers: Map<String, String>) {
        if (url.isBlank() || headers.isEmpty()) return
        if (entryHeadersMap.size > 4096) entryHeadersMap.clear()
        entryHeadersMap[url] = headers
    }

    fun entryHeadersFor(url: String): Map<String, String> =
        if (url.isBlank()) emptyMap() else entryHeadersMap[url].orEmpty()

    /**
     * 解析行业标准 M3U / TXT 单条直播线路：
     * - 拆离尾部 `$线路备注`（保留 `${(b)...}` 回看模板占位符不被误拆）；
     * - 拆离 `|User-Agent=...&Referer=...` 内联请求头并与 `#EXTVLCOPT` / `#KODIPROP` 合并；
     * - 宽容处理协议相对地址 `//...` 与未编码空格。
     */
    fun parseLiveEntry(
        raw: String,
        base: String = "",
        inheritedHeaders: Map<String, String> = emptyMap(),
    ): ParsedLiveEntry? {
        var work = raw.trim()
        if (work.isEmpty()) return null
        var lineLabel = ""
        // 拆离非 `${...}` 的尾部 `$线路名`（从后往前找最后一个独立 `$`）
        val dollarIdx = work.lastIndexOf('$')
        if (dollarIdx > 0 && (dollarIdx + 1 >= work.length || work[dollarIdx + 1] != '{')) {
            val suffix = work.substring(dollarIdx + 1).trim()
            val prefix = work.substring(0, dollarIdx).trim()
            if (prefix.contains("://") || prefix.startsWith("//")) {
                lineLabel = suffix.take(32)
                work = prefix
            }
        }
        val headers = linkedMapOf<String, String>()
        headers.putAll(inheritedHeaders)
        val pipeIdx = work.indexOf('|')
        if (pipeIdx > 0) {
            val headerPart = work.substring(pipeIdx + 1).trim()
            work = work.substring(0, pipeIdx).trim()
            headerPart.split('&').forEach { kv ->
                val eq = kv.indexOf('=')
                if (eq > 0) {
                    val k = runCatching { java.net.URLDecoder.decode(kv.substring(0, eq).trim(), "UTF-8") }.getOrElse { kv.substring(0, eq).trim() }
                    val v = runCatching { java.net.URLDecoder.decode(kv.substring(eq + 1).trim(), "UTF-8") }.getOrElse { kv.substring(eq + 1).trim() }
                    if (k.isNotBlank() && v.isNotBlank() && k.none { it.isISOControl() } && v.none { it.isISOControl() }) {
                        headers[k] = v
                    }
                }
            }
        }
        if (work.startsWith("//")) {
            val scheme = if (base.startsWith("https://", true)) "https:" else "http:"
            work = scheme + work
        }
        work = work.replace(" ", "%20")
        val normalized = runCatching { normalizeLiveUrl(work, base) }.getOrNull() ?: return null
        if (headers.isNotEmpty()) rememberEntryHeaders(normalized, headers)
        return ParsedLiveEntry(url = normalized, label = lineLabel, headers = headers)
    }

    /** 校验并规范化直播流地址：HTTP(S) 走原有严格校验，RTMP/RTSP/RTP/UDP 放行并防控制字符注入。 */
    fun normalizeLiveUrl(raw: String, base: String = ""): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty() && trimmed.none { it.isISOControl() || it.isWhitespace() }) { "直播地址无效" }
        val scheme = trimmed.substringBefore("://", "").lowercase(Locale.US)
        if (scheme in setOf("rtmp", "rtmps", "rtsp", "rtsps", "rtp", "udp")) {
            val rest = trimmed.substringAfter("://")
            require(rest.isNotBlank() && !rest.startsWith('/')) { "直播流协议地址不完整" }
            return trimmed
        }
        return CatalogParser.httpUrl(trimmed, base)
    }

    /** 校验并规范化 udpxy 代理地址（如 http://192.168.1.1:4022），非法返回空串。 */
    fun normalizeUdpxyBase(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return ""
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return ""
        if (scheme != "http" && scheme != "https") return ""
        if (uri.host.isNullOrBlank()) return ""
        return trimmed
    }

    /** 若用户配置了局域网 udpxy 代理（如 http://192.168.1.1:4022），将 rtp:// / udp:// 组播流自动重写为 HTTP 代理流。 */
    fun rewriteMulticastWithUdpxy(rawUrl: String, udpxyBase: String): String {
        val url = rawUrl.trim()
        val proxy = udpxyBase.trim().trimEnd('/')
        if (proxy.isEmpty()) return url
        val lower = url.lowercase(Locale.US)
        val proto = when {
            lower.startsWith("rtp://") -> "rtp"
            lower.startsWith("udp://") -> "udp"
            else -> return url
        }
        val target = url.substring(6).trimStart('@', '/')
        if (target.isBlank()) return url
        val base = if (proxy.startsWith("http://", true) || proxy.startsWith("https://", true)) proxy else "http://$proxy"
        return "$base/$proto/$target"
    }

    fun parseCatchupFromExtinf(extinfLine: String): CatchupSpec {
        val mode = CATCHUP_REGEX.find(extinfLine)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val source = CATCHUP_SOURCE_REGEX.find(extinfLine)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val days = CATCHUP_DAYS_REGEX.find(extinfLine)?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 30) ?: 0
        return CatchupSpec(mode = mode, sourceTemplate = source, days = days)
    }

    /**
     * 为历史 EPG 节目生成标准回看 URL（支持 IPTV `append` / `default` / `flussonic` / `shift` 模板）。
     */
    fun buildCatchupUrl(
        liveUrl: String,
        spec: CatchupSpec,
        startMs: Long,
        endMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String? {
        if (!spec.supported || liveUrl.isBlank() || startMs <= 0L) return null
        val effectiveEnd = if (endMs > startMs) endMs else startMs + 3600_000L
        val mode = spec.mode.lowercase(Locale.US)
        val template = spec.sourceTemplate.trim()

        fun formatTime(ms: Long, pattern: String): String {
            return when (pattern.lowercase(Locale.US)) {
                "timestamp", "utc" -> (ms / 1000L).toString()
                else -> SimpleDateFormat(pattern, Locale.US).apply { this.timeZone = timeZone }.format(Date(ms))
            }
        }

        fun replacePlaceholders(raw: String): String {
            var out = TEMPLATE_TOKEN.replace(raw) { m ->
                val targetMs = if (m.groupValues[1] == "b") startMs else effectiveEnd
                formatTime(targetMs, m.groupValues[2])
            }
            val startSec = (startMs / 1000L).toString()
            val endSec = (effectiveEnd / 1000L).toString()
            val durSec = ((effectiveEnd - startMs) / 1000L).coerceAtLeast(60L).toString()
            out = out
                .replace("\${start}", startSec)
                .replace("\${end}", endSec)
                .replace("\${utc}", startSec)
                .replace("\${utcend}", endSec)
                .replace("\${duration}", durSec)
                .replace("{start}", startSec)
                .replace("{end}", endSec)
            return out
        }

        return when {
            template.startsWith("http://", true) || template.startsWith("https://", true) -> {
                replacePlaceholders(template)
            }
            template.isNotBlank() && (mode == "append" || mode == "default" || mode.isEmpty()) -> {
                val suffix = replacePlaceholders(template)
                when {
                    suffix.startsWith("?") && '?' in liveUrl -> "$liveUrl&${suffix.removePrefix("?")}"
                    suffix.startsWith("&") && '?' !in liveUrl -> "$liveUrl?${suffix.removePrefix("&")}"
                    else -> liveUrl + suffix
                }
            }
            mode == "flussonic" -> {
                val uri = runCatching { URI(liveUrl) }.getOrNull() ?: return null
                val startSec = startMs / 1000L
                val durSec = ((effectiveEnd - startMs) / 1000L).coerceAtLeast(60L)
                val path = uri.rawPath.orEmpty()
                val replacedPath = when {
                    path.endsWith("/index.m3u8", true) -> path.removeSuffix("/index.m3u8") + "/index-$startSec-$durSec.m3u8"
                    path.endsWith(".m3u8", true) -> path.removeSuffix(".m3u8") + "-$startSec-$durSec.m3u8"
                    else -> path
                }
                URI(uri.scheme, uri.userInfo, uri.host, uri.port, replacedPath, uri.rawQuery, null).toASCIIString()
            }
            else -> {
                val b = formatTime(startMs, "yyyyMMddHHmmss")
                val e = formatTime(effectiveEnd, "yyyyMMddHHmmss")
                val sep = if ('?' in liveUrl) "&" else "?"
                "${liveUrl}${sep}playseek=${b}-${e}"
            }
        }
    }
}
