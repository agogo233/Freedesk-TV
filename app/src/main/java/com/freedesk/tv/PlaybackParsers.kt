package com.freedesk.tv

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

internal data class PlaybackParser(
    val name: String,
    val type: Int,
    val url: String,
    val headers: Map<String, String>,
    val issue: String = "",
    val flags: List<String> = emptyList(),
) {
    val label get() = "$name · ${when (type) { 0 -> "网页"; 1 -> "JSON"; else -> "类型$type" }}"
}

/** 跨进程/跨重启解析器健康度记忆：记住最近成功解析器并对连续失败/拒绝连接的解析器短期降权，避免反复踩坏节点。 */
internal object ParserHealthMemory {
    private const val COOLDOWN_MS = 180_000L
    private const val SAVE_INTERVAL_MS = 2_000L
    private val lastSuccess = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val failedUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lock = Any()
    @Volatile private var storeFile: File? = null
    @Volatile private var lastLoadedAt: Long = 0L
    @Volatile private var lastSavedAt: Long = 0L

    fun attachStore(file: File) {
        synchronized(lock) {
            storeFile = file
            loadLocked(force = true)
        }
    }

    /** 仅绑定文件路径（零文件锁、零线程创建），由统一延迟低优预热或首次读取触发加载。 */
    fun bindOnly(file: File) {
        storeFile = file
    }

    fun warmLoad() {
        val target = storeFile ?: return
        synchronized(lock) {
            if (storeFile == target && lastLoadedAt == 0L) loadLocked(force = true)
        }
    }

    /** 冷启动专用：主线程不持文件锁、不读盘，后台守护线程异步预热；若提前读取由 reloadIfNeeded() 按需加载。 */
    fun attachStoreAsync(file: File) {
        storeFile = file
        Thread({
            synchronized(lock) {
                if (storeFile == file) loadLocked(force = true)
            }
        }, "parser-health-init").apply { isDaemon = true }.start()
    }

    fun flush() = persistIfAttached(force = true)

    private fun reloadIfNeeded() {
        val target = storeFile ?: return
        val mtime = target.lastModified()
        if (lastLoadedAt == 0L || mtime > lastLoadedAt) {
            synchronized(lock) { loadLocked(force = lastLoadedAt == 0L) }
        }
    }

    private fun loadLocked(force: Boolean) {
        val target = storeFile ?: return
        val mtime = target.lastModified()
        if (!force && mtime <= lastLoadedAt) return
        if (!target.isFile) { lastLoadedAt = System.currentTimeMillis(); return }
        runCatching {
            val text = lockFileFor(target) { target.readText(Charsets.UTF_8) }
            val root = JSONObject(text)
            val now = System.currentTimeMillis()
            root.optJSONObject("lastSuccess")?.let { obj ->
                obj.keys().forEach { k ->
                    val v = obj.optString(k)
                    if (v.isNotBlank()) lastSuccess.putIfAbsent(k, v)
                }
            }
            root.optJSONObject("failedUntil")?.let { obj ->
                obj.keys().forEach { k ->
                    val until = obj.optLong(k, 0L)
                    if (until > now) failedUntil[k] = maxOf(failedUntil[k] ?: 0L, until)
                }
            }
            lastLoadedAt = target.lastModified().coerceAtLeast(mtime)
        }
    }

    private fun persistIfAttached(force: Boolean = false) {
        val target = storeFile ?: return
        val now = System.currentTimeMillis()
        if (!force && now - lastSavedAt < SAVE_INTERVAL_MS) return
        synchronized(lock) {
            if (!force && now - lastSavedAt < SAVE_INTERVAL_MS) return
            runCatching {
                target.parentFile?.mkdirs()
                val okObj = JSONObject()
                lastSuccess.entries.take(128).forEach { (k, v) -> okObj.put(k, v) }
                val failObj = JSONObject()
                failedUntil.entries.forEach { (k, until) -> if (until > now) failObj.put(k, until) }
                val payload = JSONObject().put("lastSuccess", okObj).put("failedUntil", failObj).toString()
                lockFileFor(target) {
                    val tmp = File(target.parentFile, "${target.name}.tmp")
                    tmp.writeText(payload, Charsets.UTF_8)
                    if (!tmp.renameTo(target)) {
                        target.writeText(payload, Charsets.UTF_8)
                        tmp.delete()
                    }
                }
                lastSavedAt = System.currentTimeMillis()
                lastLoadedAt = target.lastModified().coerceAtLeast(lastSavedAt)
            }
        }
    }

    private fun <T> lockFileFor(target: File, block: () -> T): T {
        val lf = File(target.parentFile, "${target.name}.lock")
        lf.parentFile?.mkdirs()
        return java.io.RandomAccessFile(lf, "rw").use { raf ->
            raf.channel.lock().use { block() }
        }
    }

    private fun routeKey(origin: String, flag: String) = "$origin|${flag.trim().lowercase()}"
    private fun parserKey(origin: String, name: String) = "$origin|$name"

    fun preferred(origin: String, flag: String): String? {
        reloadIfNeeded()
        return lastSuccess[routeKey(origin, flag)] ?: lastSuccess[routeKey(origin, "")]
    }

    fun cooledDown(origin: String, nowMs: Long = System.currentTimeMillis()): Set<String> {
        reloadIfNeeded()
        val prefix = "$origin|"
        val result = mutableSetOf<String>()
        failedUntil.entries.forEach { (k, until) ->
            if (k.startsWith(prefix)) {
                if (until > nowMs) result += k.removePrefix(prefix) else failedUntil.remove(k)
            }
        }
        return result
    }

    fun recordSuccess(origin: String, flag: String, parserName: String) {
        if (origin.isBlank() || parserName.isBlank()) return
        failedUntil.remove(parserKey(origin, parserName))
        lastSuccess[routeKey(origin, flag)] = parserName
        lastSuccess[routeKey(origin, "")] = parserName
        persistIfAttached()
    }

    fun recordFailure(origin: String, parserName: String, nowMs: Long = System.currentTimeMillis()) {
        if (origin.isBlank() || parserName.isBlank()) return
        failedUntil[parserKey(origin, parserName)] = nowMs + COOLDOWN_MS
        persistIfAttached()
    }

    fun clearOrigin(origin: String) {
        val prefix = "$origin|"
        lastSuccess.keys.removeIf { it.startsWith(prefix) }
        failedUntil.keys.removeIf { it.startsWith(prefix) }
        persistIfAttached(force = true)
    }
}

/** 按「当前默认/上次成功 > flag 命中 > 未冷却 JSON > 网页兜底 > 冷却中兜底」生成多解析器自动轮询队列。 */
internal fun orderParserCandidates(
    definitions: List<PlaybackParser>,
    selectedName: String,
    flag: String,
    allowWeb: Boolean,
    lastSuccessName: String? = null,
    cooledDownNames: Set<String> = emptySet(),
): List<PlaybackParser> {
    val usable = definitions.filter { it.issue.isBlank() && (it.type == 1 || (it.type == 0 && allowWeb)) }
    if (usable.size <= 1) return usable
    val normalizedFlag = flag.trim().lowercase()
    fun matchesFlag(parser: PlaybackParser): Boolean =
        normalizedFlag.isNotEmpty() && parser.flags.any { f ->
            val candidate = f.trim().lowercase()
            candidate.isNotEmpty() && (candidate == normalizedFlag || normalizedFlag.contains(candidate) || candidate.contains(normalizedFlag))
        }
    return usable.withIndex().sortedWith(
        compareBy<IndexedValue<PlaybackParser>>(
            { it.value.name in cooledDownNames },
            {
                when {
                    it.value.name == selectedName && it.value.name !in cooledDownNames -> 0
                    !lastSuccessName.isNullOrBlank() && it.value.name == lastSuccessName -> 1
                    it.value.type == 1 && matchesFlag(it.value) -> 2
                    it.value.type == 1 -> 3
                    else -> 4
                }
            },
            { it.index },
        )
    ).map { it.value }
}

/** 当插件返回直连媒体流（即使误带 parse=1）或全部外部解析器均失效时，检测原始 URL 本身是否已为直接可播媒体流。 */
internal fun extractDirectMediaFallback(playResult: String, base: String): JSONObject? {
    val raw = runCatching { JSONObject(playResult) }.getOrNull() ?: return null
    val url = normalizePlaybackUrlField(raw)
    if (url.isBlank()) return null
    val resolved = runCatching { CatalogParser.httpUrl(url, base) }.getOrNull() ?: return null
    val parsedUri = runCatching { java.net.URI(resolved) }.getOrNull() ?: return null
    val path = parsedUri.path.orEmpty().lowercase()
    val host = parsedUri.host.orEmpty().lowercase()
    val isHtmlPage = path.endsWith(".html") || path.endsWith(".htm") || path.endsWith(".xhtml")
    val isHlsPath = !isHtmlPage && (path.endsWith(".m3u8") || "/m3u8/" in path)
    val looksDirect = host == "127.0.0.1" || host == "localhost" || isHlsPath ||
        path.endsWith(".mp4") || path.endsWith(".flv") ||
        path.endsWith(".mkv") || path.endsWith(".ts") || path.endsWith(".mpd") || path.endsWith(".webm")
    if (!looksDirect) return null
    return JSONObject(raw.toString()).apply {
        put("parse", 0)
        put("jx", 0)
        remove("playUrl")
        put("url", resolved)
        if (isHlsPath && optString("mimeType").isBlank() && optString("mime").isBlank()) {
            put("mime", "application/x-mpegURL")
        }
    }
}

/** 当前点播线路解析失败时，按「同名集 > 同序号集」提取同影片其他备用线路，供自动容灾切换起播。 */
internal fun vodFallbackLineCandidates(
    media: Media,
    currentLine: String,
    currentEpisode: Episode,
    maxCandidates: Int = 4,
): List<Pair<String, Episode>> {
    if (media.domain != "vod" || media.lines.size <= 1) return emptyList()
    val currentLineObj = media.lines.firstOrNull { it.name == currentLine }
    val currentIndex = currentLineObj?.episodes?.indexOfFirst {
        it.url == currentEpisode.url && it.name == currentEpisode.name
    }?.takeIf { it >= 0 }
        ?: currentLineObj?.episodes?.indexOfFirst { it.name == currentEpisode.name }?.takeIf { it >= 0 }
        ?: 0
    val normalizedName = currentEpisode.name.trim().lowercase()
    val result = mutableListOf<Pair<String, Episode>>()
    for (line in media.lines) {
        if (line.name == currentLine || line.episodes.isEmpty()) continue
        val matched = line.episodes.firstOrNull { it.name.trim().lowercase() == normalizedName }
            ?: line.episodes.getOrNull(currentIndex)
            ?: line.episodes.singleOrNull()
            ?: line.episodes.firstOrNull { !IsoBlurayHint.looksLikeIso(it.name, it.url) }
        if (matched != null && matched.url.isNotBlank()) {
            result += line.name to matched
        }
    }
    return result.sortedBy { IsoBlurayHint.looksLikeIso(it.second.name, it.second.url) }.take(maxCandidates)
}

internal fun playbackParserDefinitions(raw: String, base: String): List<PlaybackParser> {
    val root = JSONObject(raw); val value = root.opt("parses")
    if (value == null || value == JSONObject.NULL) return emptyList()
    require(value is JSONArray && value.length() <= 256) { "仓库解析器必须是最多256项的数组" }
    val definitions = (0 until value.length()).map { index ->
        val item = value.getJSONObject(index); val name = item.getString("name").trim()
        require(name.isNotBlank() && name.length <= 128 && name.none { it.isISOControl() }) { "解析器名称无效" }
        val type = item.optInt("type", 0); val rawUrl = item.optString("url")
        if (type !in 0..1) PlaybackParser(name, type, rawUrl, emptyMap(), "此解析类型尚未接入")
        else runCatching {
            val url = if (type == 0 && rawUrl.isBlank()) "" else CatalogParser.httpUrl(rawUrl.also { require(it.isNotBlank()) }, base)
            val ext = when (val rawExt = item.opt("ext")) {
                null, JSONObject.NULL -> JSONObject()
                is JSONObject -> rawExt
                is String -> if (rawExt.isBlank()) JSONObject() else JSONObject(rawExt)
                else -> error("解析器扩展无效")
            }
            require(!ext.has("header") || ext.isNull("header") || ext.optJSONObject("header") != null)
            val headers = ext.optJSONObject("header") ?: JSONObject()
            require(headers.length() <= 32)
            val mapped = headers.keys().asSequence().associate { key ->
                require(key.matches(Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}")) && key.lowercase() !in setOf("host", "connection", "content-length", "transfer-encoding", "accept-encoding"))
                val headerValue = headers.getString(key)
                require(headerValue.length <= 8192 && headerValue.none { it.isISOControl() && it != '\t' })
                key.lowercase() to headerValue
            }
            val flagArray = ext.optJSONArray("flag")
            val flags = if (flagArray == null) emptyList() else (0 until minOf(flagArray.length(), 64)).mapNotNull { i ->
                flagArray.optString(i).trim().takeIf { it.isNotEmpty() && it.length <= 64 }
            }
            PlaybackParser(
                name = name,
                type = type,
                url = url,
                headers = mapped,
                issue = if (type == 0 && mapped.keys.any { it !in WebPlayback.supportedHeaders }) "网页解析不支持此自定义请求头" else "",
                flags = flags,
            )
        }.getOrElse { PlaybackParser(name, type, "", emptyMap(), "解析器地址或请求头配置无效") }
    }
    require(definitions.map { it.name }.distinct().size == definitions.size) { "仓库存在重名解析器，请先修正配置" }
    return definitions
}

/** Read fresh across main/:sources; AtomicFile is protected by a process and OS lock. Stores names, never credentials. */
internal object ParserChoices {
    private fun <T> locked(context: Context, origin: String, action: (AtomicFile) -> T): T = synchronized(this) {
        val name = "parser-choice-${stableId(origin)}"
        FileOutputStream(File(context.filesDir, "$name.lock"), true).channel.use { channel ->
            channel.lock().use { action(AtomicFile(File(context.filesDir, "$name.json"))) }
        }
    }
    fun read(context: Context, origin: String, token: String): String? = locked(context, origin) { file ->
        if (!file.baseFile.exists()) null else runCatching {
            require(file.baseFile.length() <= 16 * 1024)
            JSONObject(String(file.readFully(), Charsets.UTF_8)).takeIf { it.optString("token") == token }?.getString("name")
        }.getOrNull()
    }
    fun write(context: Context, registry: ParserRegistry, name: String) = locked(context, registry.source.origin) { file ->
        registry.validate(context)
        require(registry.definitions.any { it.name == name && it.issue.isBlank() }) { "此解析器尚不可用" }
        val output = file.startWrite()
        try { output.write(JSONObject().put("token", registry.token).put("name", name).toString().toByteArray(Charsets.UTF_8)); file.finishWrite(output) }
        catch (failure: Throwable) { file.failWrite(output); throw failure }
        ParserHealthMemory.clearOrigin(registry.source.origin)
    }
    fun clear(context: Context, origin: String) = locked(context, origin) {
        it.delete()
        ParserHealthMemory.clearOrigin(origin)
    }
}

internal data class ParserRegistry(val source: Source, val snapshot: LibraryStore.ConfigRevision, val definitions: List<PlaybackParser>) {
    val token = stableId(snapshot.origin, snapshot.base, JSONArray(definitions.map { parser ->
        JSONArray(listOf(parser.name, parser.type, parser.url, JSONArray(parser.headers.toSortedMap().map { JSONArray(listOf(it.key, it.value)) }), parser.issue))
    }).toString())
    fun selected(context: Context): String = ParserChoices.read(context, source.origin, token)?.takeIf { name -> definitions.any { it.name == name } }
        ?: definitions.firstOrNull()?.name.orEmpty()
    fun validate(context: Context) {
        val store = (context.applicationContext as FreedeskApplication).library
        require(store.activeRevision(source.origin) == snapshot.revision && store.readSnapshot(source.origin, snapshot.revision) == snapshot) { "仓库修订已变化，请重新选择解析器" }
        require(store.source(source.id)?.copy(health = "", checkedAt = 0) == source.copy(health = "", checkedAt = 0) && source.enabled) { "来源或批准已变化，请重新选择" }
    }
    companion object {
        fun read(context: Context, source: Source): ParserRegistry {
            val store = (context.applicationContext as FreedeskApplication).library
            val revision = store.activeRevision(source.origin)
            val snapshot = store.readSnapshot(source.origin, revision) ?: error("当前来源没有可核验的仓库修订，请重新导入配置")
            require(CatalogParser.import(snapshot.raw, snapshot.origin, snapshot.base).sources.any { it.id == source.id && it.configDigest == source.configDigest }) { "当前来源与仓库修订不匹配" }
            return ParserRegistry(source, snapshot, playbackParserDefinitions(snapshot.raw, snapshot.base)).also { it.validate(context) }
        }
    }
}

internal data class ParserPlan(
    val registry: ParserRegistry,
    val parser: PlaybackParser,
    val text: String,
    val usesDefault: Boolean,
    val selectedSnapshot: String = parser.name,
) {
    fun validate(context: Context) {
        registry.validate(context)
        require(!usesDefault || registry.selected(context) == selectedSnapshot) { "默认解析器已变化，请重试播放" }
    }
}

/** 返回多解析器自动轮询计划队列：全局解析自动按健康度与 flag 排序尝试全部可用解析器；命名解析保持严格指定。 */
internal fun playbackParserPlans(context: Context, source: Source, text: String, flag: String): List<ParserPlan> {
    val result = JSONObject(text); val prefix = result.optString("playUrl").trim()
    val named = prefix.startsWith("parse:", true)
    val effectiveFlag = result.optString("flag").ifBlank { flag }
    val global = !named && (result.optInt("jx", 0) == 1 || result.optInt("parse", 0) == 1 && prefix.isBlank() && effectiveFlag in source.vipFlags)
    if (!global && !named) return emptyList()
    require(result.optInt("parse", 0) == 1 || result.optInt("jx", 0) == 1) { "命名解析任务需要显式解析标识" }
    val registry = ParserRegistry.read(context, source)
    if (named) {
        val name = prefix.substring(6).trim()
        val parser = registry.definitions.singleOrNull { it.name == name } ?: error("当前仓库没有指定解析器，请在播放器更多中选择")
        require(parser.issue.isBlank()) { parser.issue }
        val payload = JSONObject(text).put("parse", 1).put("jx", 0).put("playUrl", (if (parser.type == 1) "json:" else "") + parser.url)
        return listOf(ParserPlan(registry, parser, payload.toString(), usesDefault = false, selectedSnapshot = parser.name))
    }
    val selectedName = registry.selected(context)
    val ordered = orderParserCandidates(
        definitions = registry.definitions,
        selectedName = selectedName,
        flag = effectiveFlag,
        allowWeb = source.webParseApproved,
        lastSuccessName = ParserHealthMemory.preferred(source.origin, effectiveFlag),
        cooledDownNames = ParserHealthMemory.cooledDown(source.origin),
    )
    if (ordered.isEmpty()) {
        val fallbackSingle = registry.definitions.singleOrNull { it.name == selectedName }
            ?: error("当前仓库没有可用解析器，请更换线路或检查配置")
        require(fallbackSingle.issue.isBlank()) { fallbackSingle.issue }
        val payload = JSONObject(text).put("parse", 1).put("jx", 0).put("playUrl", (if (fallbackSingle.type == 1) "json:" else "") + fallbackSingle.url)
        return listOf(ParserPlan(registry, fallbackSingle, payload.toString(), usesDefault = true, selectedSnapshot = selectedName))
    }
    return ordered.map { parser ->
        val payload = JSONObject(text).put("parse", 1).put("jx", 0).put("playUrl", (if (parser.type == 1) "json:" else "") + parser.url)
        ParserPlan(registry, parser, payload.toString(), usesDefault = true, selectedSnapshot = selectedName)
    }
}

internal fun playbackParserPlan(context: Context, source: Source, text: String, flag: String): ParserPlan? =
    playbackParserPlans(context, source, text, flag).firstOrNull()
