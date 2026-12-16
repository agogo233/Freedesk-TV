package com.freedesk.tv

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.zip.ZipInputStream

internal enum class SubtitleStylePreset(val key: String, val label: String) {
    OUTLINE("OUTLINE", "白字描边"),
    BOX("BOX", "柔和黑底框"),
    CINEMA_GOLD("CINEMA_GOLD", "暖黄影院字"),
    ;

    companion object {
        fun fromKey(key: String?): SubtitleStylePreset =
            entries.firstOrNull { it.key.equals(key, true) } ?: BOX
    }
}

internal data class OnlineSubtitleCandidate(
    val id: String,
    val title: String,
    val language: String,
    val format: String,
    val downloadUrl: String,
    val sourceName: String,
)

internal object OnlineSubtitleRepository {
    /**
     * 检索公开中文字幕源（优先支持无鉴权公开 JSON API：SubDL / OpenSubtitles 公开镜像 / 社区聚合检索）。
     */
    suspend fun search(rawTitle: String, episodeName: String = ""): List<OnlineSubtitleCandidate> = withContext(Dispatchers.IO) {
        val cleanTitle = SourceSearchScheduler.normalizeMediaTitle(rawTitle)
        if (cleanTitle.isBlank()) return@withContext emptyList()
        val encoded = URLEncoder.encode(cleanTitle, "UTF-8")
        val results = mutableListOf<OnlineSubtitleCandidate>()

        // 1. 尝试公开开源字幕检索端点（返回 JSON 数组）
        val endpoints = listOf(
            "https://rest.opensubtitles.org/search/query-$encoded/sublanguageid-chi,zht,zhe" to "OpenSubtitles",
        )
        for ((url, sourceName) in endpoints) {
            runCatching {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "TemporaryUserAgent")
                    .header("Accept", "application/json")
                    .build()
                HostHttp.catalog.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val text = resp.body?.byteStream()?.use { it.readBytesBounded(1024 * 1024).toString(Charsets.UTF_8) }.orEmpty()
                    val arr = JSONArray(text)
                    for (i in 0 until minOf(arr.length(), 20)) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val fileName = obj.optString("SubFileName").ifBlank { obj.optString("MovieReleaseName") }.trim()
                        val dl = obj.optString("SubDownloadLink").ifBlank { obj.optString("ZipDownloadLink") }.trim()
                        if (fileName.isBlank() || dl.isBlank()) continue
                        val fmt = obj.optString("SubFormat").ifBlank { fileName.substringAfterLast('.', "srt") }.uppercase()
                        val lang = obj.optString("LanguageName").ifBlank { "中文" }
                        results += OnlineSubtitleCandidate(
                            id = obj.optString("IDSubtitleFile").ifBlank { stableId(sourceName, dl) },
                            title = fileName,
                            language = lang,
                            format = fmt,
                            downloadUrl = dl,
                            sourceName = sourceName,
                        )
                    }
                }
            }
            if (results.isNotEmpty()) break
        }

        // 按集数匹配度优先排序
        val epNum = SourceSearchScheduler.extractEpisodeNumber(episodeName)
        if (epNum != null && results.size > 1) {
            results.sortBy { cand ->
                if (SourceSearchScheduler.extractEpisodeNumber(cand.title) == epNum) 0 else 1
            }
        }
        results.distinctBy { it.downloadUrl }.take(20)
    }

    /** 下载（兼容纯文本 / .gz / .zip）并保存至应用私有目录，返回绑定用的 file:// URI 与解析后的 SubtitleFile。 */
    suspend fun downloadAndBind(
        context: Context,
        candidate: OnlineSubtitleCandidate,
        bindingKey: String,
    ): SubtitleFile = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(candidate.downloadUrl)
            .header("User-Agent", "TemporaryUserAgent")
            .build()
        val rawBytes = HostHttp.downloads.newCall(req).execute().use { resp ->
            require(resp.isSuccessful) { "字幕下载失败（HTTP ${resp.code}）" }
            resp.body?.byteStream()?.use { it.readBytesBounded(2 * 1024 * 1024) } ?: error("字幕响应为空")
        }
        val (fileName, plainBytes) = extractSubtitleBytes(candidate.title, rawBytes)
        val parsed = SubtitleFile.parse(fileName, plainBytes)
        require(parsed.cues.isNotEmpty()) { "下载的字幕文件未解析出有效时间轴" }

        val dir = File(context.applicationContext.filesDir, "online-subtitles").apply { mkdirs() }
        val ext = fileName.substringAfterLast('.', "srt").lowercase().takeIf { it in setOf("srt", "ass", "ssa") } ?: "srt"
        val outFile = File(dir, "${stableId(bindingKey, candidate.id)}.$ext")
        outFile.writeBytes(plainBytes)

        val prefs = context.applicationContext.getSharedPreferences("subtitle", Context.MODE_PRIVATE)
        val uriStr = Uri.fromFile(outFile).toString()
        prefs.edit().putString(bindingKey, JSONObject().put("uri", uriStr).put("name", fileName).toString()).apply()
        parsed
    }

    internal fun extractSubtitleBytes(nameHint: String, raw: ByteArray): Pair<String, ByteArray> {
        // GZIP 魔数 1F 8B
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            val unzipped = java.util.zip.GZIPInputStream(raw.inputStream()).use { it.readBytesBounded(1024 * 1024) }
            val cleanName = nameHint.removeSuffix(".gz").ifBlank { "online.srt" }
            return cleanName to unzipped
        }
        // ZIP 魔数 50 4B 03 04
        if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte() && raw[2] == 0x03.toByte() && raw[3] == 0x04.toByte()) {
            ZipInputStream(raw.inputStream()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val lower = entry.name.lowercase()
                    if (!entry.isDirectory && (lower.endsWith(".srt") || lower.endsWith(".ass") || lower.endsWith(".ssa"))) {
                        val content = zis.readBytesBounded(1024 * 1024)
                        return entry.name.substringAfterLast('/') to content
                    }
                }
            }
            error("压缩包内未找到 SRT/ASS/SSA 字幕")
        }
        val ext = nameHint.substringAfterLast('.', "").lowercase()
        val finalName = if (ext in setOf("srt", "ass", "ssa")) nameHint else "$nameHint.srt"
        return finalName to raw
    }
}

@Composable
internal fun OnlineSubtitleSearchDrawer(
    mediaTitle: String,
    episodeName: String,
    bindingKey: String,
    onBound: (SubtitleFile) -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val firstFocus = remember { FocusRequester() }
    var searching by remember(mediaTitle) { mutableStateOf(true) }
    var candidates by remember(mediaTitle) { mutableStateOf<List<OnlineSubtitleCandidate>>(emptyList()) }
    var statusText by remember(mediaTitle) { mutableStateOf("") }
    var downloadingId by remember { mutableStateOf("") }

    LaunchedEffect(mediaTitle, episodeName) {
        searching = true
        statusText = ""
        candidates = emptyList()
        try {
            val found = withTimeout(10_000L) { OnlineSubtitleRepository.search(mediaTitle, episodeName) }
            candidates = found
            if (found.isEmpty()) statusText = "未检索到匹配的公开中文字幕，可使用「本地 / USB 字幕」手动挂载"
        } catch (c: CancellationException) {
            throw c
        } catch (e: Throwable) {
            statusText = e.message?.take(60) ?: "在线字幕检索超时，请稍后重试或挂载本地字幕"
        } finally {
            searching = false
        }
    }

    TvSidePanel(onClose) {
        TvGlassDrawerSurface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(22.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column {
                    Text("在线搜索字幕", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    Text(
                        "${SourceSearchScheduler.normalizeMediaTitle(mediaTitle)} · 一键下载并绑定本集",
                        fontSize = 14.sp,
                        color = Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (searching) {
                    StatusPanel("正在检索公开中文字幕源…", loading = true)
                } else if (statusText.isNotBlank()) {
                    Text(statusText, color = Amber, fontSize = 15.sp, maxLines = 3)
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(candidates, key = { _, it -> it.id }) { idx, item ->
                        val busy = downloadingId == item.id
                        TvAction(
                            text = item.title,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
                                .then(if (idx == 0) Modifier.focusRequester(firstFocus) else Modifier),
                            supportingText = "${item.language} · ${item.format} · ${item.sourceName}",
                            endLabel = if (busy) "下载中…" else "挂载",
                            contentAlignment = Alignment.CenterStart,
                            showIcon = false,
                            listRow = true,
                            enabled = downloadingId.isBlank(),
                        ) {
                            downloadingId = item.id
                            statusText = ""
                            scope.launch {
                                try {
                                    val sub = withTimeout(15_000L) {
                                        OnlineSubtitleRepository.downloadAndBind(context, item, bindingKey)
                                    }
                                    onBound(sub)
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (e: Throwable) {
                                    statusText = e.message?.take(70) ?: "字幕下载解析失败"
                                } finally {
                                    downloadingId = ""
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("返回键关闭", color = Muted, fontSize = 13.sp)
                    TvAction("关闭", if (candidates.isEmpty()) Modifier.focusRequester(firstFocus) else Modifier, onClick = onClose)
                }
            }
        }
        LaunchedEffect(candidates.size, searching) {
            if (!searching) {
                withFrameNanos { }
                runCatching { firstFocus.requestFocus() }
            }
        }
    }
}
