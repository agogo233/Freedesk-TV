package com.freedesk.tv.youtube

import com.freedesk.tv.readBytesBounded
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Public TV protocol adapter. No Data API key, imported account or upstream OAuth identity. */
internal class YouTubeTvProvider(context: android.content.Context? = null, private val verifyPlaybackSession: Boolean = true, private val playbackSettings: YouTubeSettings? = null,
    private val credential: (suspend () -> String)? = null) : Closeable {
    private val appContext = context?.applicationContext
    private val proofScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val proofLock = Any()
    @Volatile private var proof: YouTubeTvProof.Result? = null
    private var proofJob: Deferred<YouTubeTvProof.Result>? = null
    private var livingRoomId = ""; private var originalVisitor = ""; private var challengeRequestKey = ""
    private var proofServiceKey = ""
    private val http = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()
    private val tvCatalogHttp by lazy { http.newBuilder().retryOnConnectionFailure(false).build() }
    private val mediaClient = http.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).addInterceptor(YouTubeMediaRedirects()).build()
    private var client: JSONObject? = null
    private val clientLock = Any()
    private val channelRecords = linkedMapOf<String, Pair<Long, JSONObject>>()
    private var playerScript: String? = null
    private var signatureTimestamp: Int? = null
    private var playerCode: String? = null
    private val nDecoder = context?.let { YouTubeTvNDecoder(it) }

    private suspend fun client(): JSONObject = clientWithRequestClient(http)

    private suspend fun clientWithRequestClient(requestClient: OkHttpClient): JSONObject {
        synchronized(clientLock) { client?.let { JSONObject(it.toString()) } }?.let { return it }
        val html = requestWithClient(Request.Builder().url("https://www.youtube.com/tv").header("User-Agent", TV_AGENT).build(), requestClient)
        val version = Regex("\"INNERTUBE_CLIENT_VERSION\"\\s*:\\s*\"([^\"]{1,100})\"").find(html)?.groupValues?.get(1)
            ?: throw IOException("YouTube 电视客户端配置未返回版本，无法继续请求")
        val record = JSONObject().put("clientName", "TVHTML5").put("clientVersion", version)
            .put("hl", "zh-CN").put("gl", "US").put("utcOffsetMinutes", 480)
            .put("clientScreen", "WATCH").put("userAgent", TV_AGENT)
        Regex("\"VISITOR_DATA\"\\s*:\\s*\"([A-Za-z0-9_%=+/-]{1,4096})\"").find(html)?.groupValues?.get(1)?.let { record.put("visitorData", it) }
        livingRoomId = tvConfigurationString(html, "LIVING_ROOM_PO_TOKEN_ID").orEmpty()
        originalVisitor = tvConfigurationString(html, "visitorData") ?: record.optString("visitorData")
        playerScript = tvPlayerScriptUrl(html)
        synchronized(clientLock) { client = record }
        return JSONObject(record.toString())
    }

    suspend fun page(query: String = "", continuation: String = "", owner: String = "", accessToken: String = ""): YouTubePage {
        require(query.length <= 200 && continuation.length <= 16384)
        val body = JSONObject()
        if (continuation.isNotEmpty()) body.put("continuation", continuation)
        else if (query.isNotBlank()) body.put("query", query.trim())
        else body.put("browseId", owner.ifBlank { "default" })
        return decodeCancellableYouTubeCatalog(call(if (query.isBlank()) "browse" else "search", body, accessToken), ::parseTvCatalog)
    }

    suspend fun homeBatch(topicId: String, continuation: String = "", accessToken: String = "", onPage: (YouTubePage) -> Unit = {}): YouTubeHomeBatch {
        return loadYouTubeHomeBatch(continuation, onPage) { cursor -> homeVideos(topicId, cursor, accessToken) }
    }

    suspend fun homeVideos(topicId: String, continuation: String = "", accessToken: String = ""): YouTubePage {
        val topic = youtubeHomeTopics.firstOrNull { it.id == topicId } ?: throw IllegalArgumentException("未知专题")
        return publicVideoCatalog("home-${topic.id}", topic.owner, topic.query,
            if (topic.id == "default") "热门视频" else topic.query.ifBlank { topic.label }, continuation,
            "",
            if (topic.id == "default") "推荐列表不足，已接续公开发现目录补充（非个性化推荐）" else "主题列表不足，已接续公开主题发现目录补充")
    }

    private suspend fun publicVideoCatalog(scope: String, owner: String, query: String, discoveryQuery: String,
        continuation: String, accessToken: String, discoveryNotice: String): YouTubePage {
        val route = youtubeCatalogCursor(scope, continuation)
        val backend = route?.backend ?: if (query.isBlank()) "browse" else "search"
        suspend fun searched(token: String): YouTubePage = search(query.ifBlank { discoveryQuery },
            YouTubeSearchFilter(order = "relevance"), token, "")
        fun wrap(result: YouTubePage, selectedBackend: String): YouTubePage = result.copy(
            items = result.items.filter { it.kind == "video" }, next = youtubeCatalogNextCursor(scope, selectedBackend, result.next),
            notice = if (selectedBackend == "search" && query.isBlank()) discoveryNotice else result.notice)
        if (query.isNotBlank() && backend != "search") throw IOException("目录续页与当前分类不匹配，请刷新")
        if (backend == "search") return wrap(searched(route?.token.orEmpty()), "search")
        if (backend == "discovery") return wrap(searched(""), "search")
        val feed = page(continuation = route?.token.orEmpty(), owner = owner, accessToken = accessToken)
        if (route == null && feed.items.none { it.kind == "video" }) return wrap(searched(""), "search")
        return wrap(feed, "browse")
    }

    suspend fun category(section: String, continuation: String = "", accessToken: String = ""): YouTubePage {
        require(section in setOf("直播", "短视频", "订阅"))
        require(continuation.length <= 16384)
        if (section == "订阅" && accessToken.isBlank()) return YouTubePage(emptyList(), "", "请先在账号页扫码登录，再查看订阅和订阅短视频")
        if (section == "短视频") return webShorts(continuation.removePrefix("shorts:"))
        val body = JSONObject()
        if (continuation.isNotBlank()) body.put("continuation", continuation)
        else body.put("browseId", if (section == "直播") "FEtopics_live" else "FEsubscriptions")
        val response = call("browse", body, if (section == "订阅") accessToken else "", accountCatalog = section == "订阅")
        return decodeCancellableYouTubeCatalog(response, ::parseTvCatalog)
    }

    private var webVersion: String? = null
    private suspend fun webShorts(cursor: String): YouTubePage {
        val agent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/130.0.0.0 Safari/537.36"
        val version = webVersion ?: run {
            val html = request(Request.Builder().url("https://www.youtube.com/").header("User-Agent", agent).build())
            Regex("\"INNERTUBE_CLIENT_VERSION\"\\s*:\"([^\"]{1,100})\"").find(html)?.groupValues?.get(1)
                ?: throw IOException("YouTube Shorts网页客户端配置暂不可用")
        }.also { webVersion = it }
        suspend fun reel(token: String): JSONObject {
            val body = JSONObject().put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB").put("clientVersion", version).put("hl", "zh-CN").put("gl", "US")))
            if (token.isBlank()) body.put("disablePlayerResponse", true).put("inputType", "REEL_WATCH_INPUT_TYPE_SEEDLESS").put("params", "CA8%3D") else body.put("sequenceParams", token)
            val endpoint = if (token.isBlank()) "reel_item_watch" else "reel_watch_sequence"
            return requestJson(Request.Builder().url("https://www.youtube.com/youtubei/v1/reel/$endpoint")
                .header("User-Agent", agent).header("Origin", "https://www.youtube.com").header("Referer", "https://www.youtube.com/")
                .header("X-Youtube-Client-Name", "1").header("X-Youtube-Client-Version", version)
                .post(body.toString().toRequestBody("application/json".toMediaType())).build())
        }
        val first = decodeCancellableYouTubeCatalog(reel(cursor), ::parseReelCatalog)
        if (cursor.isBlank() && first.next.isNotBlank()) {
            val following = decodeCancellableYouTubeCatalog(reel(first.next.removePrefix("shorts:")), ::parseReelCatalog)
            return following.copy(items = (first.items + following.items).distinctBy { it.id })
        }
        return first
    }

    suspend fun topicVideos(section: String, topicId: String, filter: YouTubeMusicFilter, continuation: String, accessToken: String): YouTubePage {
        require(section in listOf("音乐", "直播"))
        val topic = (if (section == "音乐") youtubeMusicTopics else youtubeLiveTopics).firstOrNull { it.id == topicId }
            ?: throw IllegalArgumentException("未知分类")
        if (section == "音乐" && !filter.active()) return publicVideoCatalog("music-${topic.id}",
            if (topicId == "default") "FEtopics_music" else "", topic.query, topic.query.ifBlank { "音乐" }, continuation, "",
            "音乐推荐列表不足，已接续公开音乐发现目录补充（非个性化推荐）")
        if (section == "直播" && topicId == "default" && !filter.active()) {
            require(continuation.length <= 16384)
            return category("直播", continuation, accessToken)
        }
        require(continuation.length <= 4096)
        if (accessToken.isBlank()) {
            throw IllegalStateException("该分类筛选需要先在账号页扫码登录")
        }
        val url = HttpUrl.Builder().scheme("https").host("www.googleapis.com").addPathSegments("youtube/v3/search")
            .addQueryParameter("part", "snippet").addQueryParameter("type", "video").addQueryParameter("maxResults", "50").addQueryParameter("order", "date")
            .apply {
                if (section == "直播") addQueryParameter("eventType", "live")
                addQueryParameter("videoCategoryId", if (section == "音乐") "10" else topic.category)
                if (topic.query.isNotBlank()) addQueryParameter("q", topic.query)
                if (section == "音乐") {
                    if (filter.duration != "any") addQueryParameter("videoDuration", filter.duration)
                    if (filter.language.isNotBlank()) addQueryParameter("relevanceLanguage", filter.language)
                    if (filter.days > 0) addQueryParameter("publishedAfter", filter.after.ifBlank { filter.refreshedDate().after })
                }
                if (continuation.isNotBlank()) addQueryParameter("pageToken", continuation)
            }.build()
        val json = requestJson(Request.Builder().url(url).header("Authorization", "Bearer $accessToken").build())
        return withContext(Dispatchers.Default) {
        val items = json.optJSONArray("items") ?: JSONArray()
        YouTubePage((0 until items.length()).mapNotNull { index ->
            ensureActive()
            val row = items.optJSONObject(index) ?: return@mapNotNull null
            val id = row.optJSONObject("id")?.optString("videoId").orEmpty().takeIf(::isYouTubeVideoId) ?: return@mapNotNull null
            val snippet = row.optJSONObject("snippet") ?: return@mapNotNull null
            val published = snippet.optString("publishedAt").take(100)
            YouTubeItem(id, org.jsoup.parser.Parser.unescapeEntities(snippet.optString("title"), false).take(300), snippet.optString("channelTitle").take(200), snippet.optString("channelId"),
                snippet.optJSONObject("thumbnails")?.optJSONObject("medium")?.optString("url").orEmpty(), description = snippet.optString("description").take(1000), published = published.take(10), publishedAt = published)
        }, json.optString("nextPageToken"))
        }
    }

    suspend fun search(query: String, filter: YouTubeSearchFilter, continuation: String, accessToken: String): YouTubePage {
        if (youtubeWindowDateSearch(filter)) return tvSearch(query, filter.copy(order = "relevance"), continuation).also {
            if (it.notice.startsWith("TV_MAIN_KIND_MISMATCH:")) throw IOException("电视搜索未遵循所选类型，请刷新后重试")
        }.copy(notice = "当前为公开搜索，按已加载窗口可识别日期排序，缺少日期保留来源顺序；不代表全部结果的服务端最新发布排序")
        if (youtubeSearchBackend(filter, accessToken.isNotBlank()) == "tv-typed-v1")
            return tvSearch(query, filter, continuation, accessToken).also {
                if (it.notice.startsWith("TV_MAIN_KIND_MISMATCH:")) throw IOException("电视搜索未遵循所选类型，请刷新后重试")
            }
        // Exact date/duration combinations retain their Data API semantics.
        if (accessToken.isBlank()) {
            throw IllegalStateException("服务端搜索筛选需要先在账号页扫码登录")
        }
        val json = requestJson(Request.Builder().url(youtubeSearchUrl(query, filter, continuation)).header("Authorization", "Bearer $accessToken").build())
        return decodeYouTubeCatalog(json) { parseTvSearchPage(it, filter.type) }
    }

    /** Type-only relevance search. Cursors remain on this protocol for the entire batch. */
    suspend fun tvSearch(query: String, filter: YouTubeSearchFilter, continuation: String, accessToken: String = ""): YouTubePage =
        decodeCancellableYouTubeCatalog(callWithRequestClient("search", youtubeTvSearchBody(query, filter, continuation), accessToken, tvCatalogHttp)) { json, checkActive -> parseTvSearchCatalog(json, filter.type, checkActive) }

    suspend fun tvPlaylistVideos(id: String, cursor: String, accessToken: String = ""): YouTubePage =
        decodeCancellableYouTubeCatalog(callWithRequestClient("browse", youtubeTvPlaylistBody(id, cursor), accessToken, tvCatalogHttp), ::parseTvPlaylistCatalog).also {
            if (it.notice.startsWith("TV_MAIN_KIND_MISMATCH:")) throw IOException("电视播放列表返回类型异常，请刷新后重试")
        }

    suspend fun subscriptions(accessToken: String, continuation: String = ""): YouTubePage {
        require(continuation.length <= 4096)
        val url = HttpUrl.Builder().scheme("https").host("www.googleapis.com").addPathSegments("youtube/v3/subscriptions")
            .addQueryParameter("part", "snippet").addQueryParameter("mine", "true").addQueryParameter("maxResults", "50")
            .apply { if (continuation.isNotBlank()) addQueryParameter("pageToken", continuation) }.build()
        val json = requestJson(Request.Builder().url(url).header("Authorization", "Bearer $accessToken").build())
        return withContext(Dispatchers.Default) {
        val rows = json.optJSONArray("items") ?: JSONArray()
        YouTubePage((0 until rows.length()).mapNotNull { index ->
            ensureActive()
            val snippet = rows.optJSONObject(index)?.optJSONObject("snippet") ?: return@mapNotNull null
            val id = snippet.optJSONObject("resourceId")?.optString("channelId").orEmpty()
            if (!youtubeChannelIdPattern.matches(id)) return@mapNotNull null
            YouTubeItem(id, snippet.optString("title"), channelId = id, kind = "channel",
                thumbnail = snippet.optJSONObject("thumbnails")?.optJSONObject("medium")?.optString("url").orEmpty())
        }, json.optString("nextPageToken"))
        }
    }

    /** Batch public video metadata with the user's existing read permission; no manual API key. */
    suspend fun metadata(items: List<YouTubeItem>, accessToken: String): List<YouTubeItem> = withContext(Dispatchers.Default) {
        val records = mutableMapOf<String, JSONObject>()
        for (ids in items.filter { it.kind == "video" }.map { it.id }.distinct().chunked(50)) {
            val url = HttpUrl.Builder().scheme("https").host("www.googleapis.com").addPathSegments("youtube/v3/videos")
                .addQueryParameter("part", "snippet,statistics").addQueryParameter("id", ids.joinToString(",")).build()
            val rows = requestJson(Request.Builder().url(url).header("Authorization", "Bearer $accessToken").build()).optJSONArray("items")
            if (rows != null) repeat(rows.length()) { ensureActive(); rows.optJSONObject(it)?.let { row -> records[row.optString("id")] = row } }
        }
        items.map { item ->
            ensureActive()
            val row = records[item.id] ?: return@map item
            val snippet = row.optJSONObject("snippet")
            item.copy(description = snippet?.optString("description").orEmpty().take(1000).ifBlank { item.description },
                channel = snippet?.optString("channelTitle").orEmpty().take(200).ifBlank { item.channel },
                channelId = snippet?.optString("channelId").orEmpty().takeIf(youtubeChannelIdPattern::matches) ?: item.channelId,
                published = snippet?.optString("publishedAt").orEmpty().take(10).ifBlank { item.published },
                publishedAt = snippet?.optString("publishedAt").orEmpty().take(100).ifBlank { item.publishedAt },
                views = row.optJSONObject("statistics")?.optString("viewCount").orEmpty().takeIf { it.matches(Regex("[0-9]{1,20}")) }
                    ?.let { "$it 次观看" } ?: item.views)
        }
    }

    private suspend fun channelRecord(id: String, accessToken: String): JSONObject {
        require(id.matches(Regex("UC[A-Za-z0-9_-]{22}")))
        synchronized(channelRecords) { channelRecords[id]?.takeIf { System.currentTimeMillis() - it.first in 0..600_000 }?.let { return it.second } }
        val url = HttpUrl.Builder().scheme("https").host("www.googleapis.com").addPathSegments("youtube/v3/channels")
            .addQueryParameter("part", "snippet,contentDetails").addQueryParameter("id", id).build()
        val row = requestJson(Request.Builder().url(url).header("Authorization", "Bearer $accessToken").build())
            .optJSONArray("items")?.optJSONObject(0) ?: throw IOException("该博主频道暂不可用")
        require(row.optString("id") == id)
        synchronized(channelRecords) { channelRecords[id] = System.currentTimeMillis() to row; while (channelRecords.size > 16) channelRecords.remove(channelRecords.keys.first()) }
        return row
    }

    suspend fun channelAvatar(id: String, accessToken: String): String = tvChannelAvatar(channelRecord(id, accessToken)
        .optJSONObject("snippet")?.optJSONObject("thumbnails")?.optJSONObject("medium")?.optString("url").orEmpty())

    suspend fun channelVideos(id: String, continuation: String, accessToken: String): YouTubePage {
        require(continuation.length <= 4096 && accessToken.isNotBlank())
        val channel = channelRecord(id, accessToken)
        val playlist = channel.optJSONObject("contentDetails")?.optJSONObject("relatedPlaylists")?.optString("uploads").orEmpty()
        require(youtubePlaylistId(playlist) == playlist) { "该频道未提供上传视频列表" }
        val page = playlistVideos(playlist, continuation, accessToken)
        return page.copy(items = page.items.map { it.copy(channel = channel.optJSONObject("snippet")?.optString("title").orEmpty().take(200), channelId = id) })
    }

    /** Read-only catalog; order is playlist position, never the global newest-first preference. */
    suspend fun playlistVideos(id: String, continuation: String, accessToken: String): YouTubePage {
        require(accessToken.isNotBlank()) { "播放列表目录需要先在账号页扫码登录" }
        val json = requestJson(Request.Builder().url(youtubePlaylistItemsUrl(id, continuation))
            .header("Authorization", "Bearer $accessToken").build())
        return decodeYouTubeCatalog(json, ::parseTvPlaylistPage)
    }

    suspend fun chapters(id: String, accessToken: String): List<TvChapter> {
        require(youtubeVideoId(id) == id)
        return tvChapters(call("next", JSONObject().put("videoId", id), accessToken))
    }

    suspend fun recommendedVideos(id: String, cursor: String = "", accessToken: String = ""): YouTubePage {
        return decodeCancellableYouTubeCatalog(callWithRequestClient("next", youtubeRecommendationsBody(id, cursor), accessToken, tvCatalogHttp), ::parseTvRecommendations)
    }

    suspend fun playback(id: String, accessToken: String = "", preferredHeight: Int = 0, preferredFormat: String = ""): TvPlayback {
        require(youtubeVideoId(id) == id)
        playerTimestamp()
        if (verifyPlaybackSession) ensureTvProof()
        val response = playerResponse(id, accessToken)
        val firstLive = tvIsLive(response)
        if (appContext != null && appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            val streams = response.optJSONObject("streamingData")
            val formats = listOf("formats", "adaptiveFormats").flatMap { name -> val rows = streams?.optJSONArray(name)
                (0 until (rows?.length() ?: 0)).mapNotNull { rows?.optJSONObject(it) } }
            android.util.Log.d("FreedeskLiveShape", JSONObject().put("firstLive", firstLive)
                .put("formatCount", formats.size).put("urlCount", formats.count { it.optString("url").isNotBlank() })
                .put("cipherCount", formats.count { it.has("signatureCipher") || it.has("cipher") })
                .put("hasHls", streams?.optString("hlsManifestUrl").orEmpty().isNotBlank())
                .put("hasDash", streams?.optString("dashManifestUrl").orEmpty().isNotBlank())
                .put("hasSabr", streams?.optString("serverAbrStreamingUrl").orEmpty().isNotBlank()).toString())
        }
        val sabr = sabrConfiguration(response, id, accessToken)
        val direct = try { parseTvPlayback(response) } catch (e: IOException) {
            if (sabr == null || response.optJSONObject("playabilityStatus")?.optString("status") != "OK") throw e
            TvPlayback("")
        }
        val audio = sabr?.formats?.firstOrNull { it.height == 0 }
        val additional = if (audio == null) emptyList() else sabr.formats.filter { it.height > 0 }.map { format ->
            TvStreamOption("sabr-${format.itag}", tvQualityLabel(format.height, format.fps, format.hdr), format.height,
                "sabr://${sabr.id}/${format.key}", "sabr://${sabr.id}/${audio.key}", format.mime, format.width, format.fps, format.codecs, format.hdr)
        }
        val options = (direct.options + additional).sortedWith(compareByDescending<TvStreamOption> { it.height }
            .thenBy { if (it.codecs.startsWith("avc")) 0 else if (it.codecs.startsWith("vp")) 1 else 2 }.thenBy { it.fps })
        val playable = if (tvIsLive(response)) options.filter(::tvLiveStreamCompatible) else options
        if (playable.isEmpty()) throw IOException("当前来源未提供兼容的播放格式")
        val preferred = playable.firstOrNull { preferredFormat.isNotBlank() && tvFormatPreference(it) == preferredFormat && supportedTvQuality(it, appContext, playbackSettings) }
            ?: if (preferredHeight > 0) playable.firstOrNull { it.height in 1..preferredHeight && supportedTvQuality(it, appContext, playbackSettings) } else null
        val selected = if (tvIsLive(response) && direct.selectedId == "manifest") null else preferred ?: if (direct.video.isBlank() || tvIsLive(response) && !tvLiveStreamCompatible(direct.options.firstOrNull { it.id == direct.selectedId } ?: TvStreamOption("", "", 0, ""))) playable.firstOrNull { it.height in 1..720 && supportedTvQuality(it, appContext, playbackSettings) } else null
        val resolved = if (selected == null) decodeMedia(direct.copy(options = playable, sabr = sabr))
            else selectQuality(selected, playable, sabr)
        if (appContext != null && appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            val details = response.optJSONObject("videoDetails")
            val liveDetails = response.optJSONObject("microformat")?.optJSONObject("playerMicroformatRenderer")?.optJSONObject("liveBroadcastDetails")
            android.util.Log.d("FreedeskLiveShape", JSONObject().put("firstLive", firstLive).put("finalLive", tvIsLive(response))
                .put("requestedIdMatchesResponse", details?.optString("videoId") == id)
                .put("hasIsLive", details?.has("isLive") == true).put("hasIsLiveNow", liveDetails?.has("isLiveNow") == true)
                .put("isPostLiveDvr", details?.optBoolean("isPostLiveDvr") == true).put("isUpcoming", details?.optBoolean("isUpcoming") == true)
                .put("isLive", details?.optBoolean("isLive") == true).put("isLiveContent", details?.optBoolean("isLiveContent") == true)
                .put("lengthSeconds", details?.optString("lengthSeconds")?.toLongOrNull() ?: -1)
                .put("isLiveNow", liveDetails?.optBoolean("isLiveNow") == true).put("hasStart", liveDetails?.has("startTimestamp") == true)
                .put("hasEnd", liveDetails?.has("endTimestamp") == true).put("mp4", resolved.mime == "video/mp4")
                .put("separateAudio", resolved.audio.isNotBlank()).put("hasProof", proof != null).toString())
        }
        return resolved.copy(videoId = id, captions = tvCaptions(response), chapters = tvChapters(response),
            audioOptions = sabr?.formats?.filter { it.height == 0 }?.map { TvAudioOption(it.key, it.audioLabel.ifBlank { "默认音轨" } + " · ${it.codecs}", it.audioLanguage) }.orEmpty(),
            description = response.optJSONObject("videoDetails")?.optString("shortDescription").orEmpty().take(10_000),
            channelId = response.optJSONObject("videoDetails")?.optString("channelId").orEmpty().takeIf { it.matches(Regex("UC[A-Za-z0-9_-]{22}")) }.orEmpty(),
            channelTitle = response.optJSONObject("videoDetails")?.optString("author").orEmpty().take(200), storyboard = tvStoryboard(response),
            live = tvIsLive(response))
    }

    private suspend fun playerTimestamp(): Int {
        client()
        return signatureTimestamp ?: run {
            val config = request(Request.Builder().url("https://www.youtube.com/tv_config?action_get_config=true&client=lb4&theme=cl")
                .header("User-Agent", TV_AGENT).build())
            challengeRequestKey = tvConfigurationString(config, "challengeRequestKey").orEmpty()
            val url = tvLivingRoomPlayerScriptUrl(config)
                ?: throw IOException("YouTube 电视启动配置未提供匹配的播放器脚本")
            playerScript = url
            val script = playerScriptText(url)
            playerCode = script
            tvSignatureTimestamp(script)?.also { signatureTimestamp = it }
                ?: throw IOException("YouTube 播放器脚本未提供可识别签名时间戳")
        }
    }

    private suspend fun playerResponse(id: String, accessToken: String, reloadToken: String = ""): JSONObject {
        require(youtubeVideoId(id) == id)
        val timestamp = playerTimestamp()
        val playbackContext = JSONObject().put("contentPlaybackContext", JSONObject()
            .put("signatureTimestamp", timestamp).put("html5Preference", "HTML5_PREF_WANTS"))
            .put("devicePlaybackCapabilities", JSONObject().put("supportXhr", false))
        if (reloadToken.isNotBlank()) playbackContext.put("reloadPlaybackContext", JSONObject().put("reloadPlaybackParams", JSONObject().put("token", reloadToken)))
        val nonce = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        return call("player", JSONObject().put("videoId", id).put("contentCheckOk", true)
            .put("racyCheckOk", true).put("cpn", nonce).put("playbackContext", playbackContext), accessToken).also { response ->
                // Keep each response's nonce with its formats, including later quality switches.
                // A mutable provider-wide last nonce would mix concurrent preparations.
                val streams = response.optJSONObject("streamingData")
                for (name in listOf("formats", "adaptiveFormats")) {
                    val rows = streams?.optJSONArray(name) ?: continue
                    for (index in 0 until rows.length()) rows.optJSONObject(index)?.let { format ->
                        val url = format.optString("url")
                        if (url.isNotBlank()) format.put("url", tvMediaPlaybackNonce(url, nonce))
                    }
                }
            }
    }

    private fun sabrConfiguration(response: JSONObject, id: String, accessToken: String, sessionId: String = java.util.UUID.randomUUID().toString()): SabrConfig? {
        val streaming = response.optJSONObject("streamingData") ?: return null
        val url = streaming.optString("serverAbrStreamingUrl").takeIf { tvMediaUrl(it) != null } ?: return null
        val encoded = response.optJSONObject("playerConfig")?.optJSONObject("mediaCommonConfig")
            ?.optJSONObject("mediaUstreamerRequestConfig")?.optString("videoPlaybackUstreamerConfig").orEmpty()
        if (encoded.isBlank() || encoded.length > 512 * 1024) return null
        val config = runCatching { com.freedesk.tv.CompatBase64.decodeUrl(encoded) }
            .recoverCatching { com.freedesk.tv.CompatBase64.decodeStd(encoded) }.getOrNull() ?: return null
        val array = streaming.optJSONArray("adaptiveFormats") ?: return null
        val rows = (0 until array.length().coerceAtMost(300)).mapNotNull(array::optJSONObject)
        val audio = rows.filter { it.optString("mimeType").startsWith("audio/") && !it.optBoolean("isDrc") }
            .sortedWith(compareByDescending<JSONObject> { it.optJSONObject("audioTrack")?.optBoolean("audioIsDefault") == true }
                .thenByDescending { it.optString("mimeType").startsWith("audio/mp4") }.thenByDescending { it.optInt("bitrate") }).take(64)
        if (audio.isEmpty()) return null
        val fallbackDuration = response.optJSONObject("videoDetails")?.optString("lengthSeconds")?.toLongOrNull()?.times(1000) ?: 0L
        val formats = (rows.filter { it.optInt("height") in 1..2160 && it.optString("mimeType").startsWith("video/") } + audio).mapNotNull { row ->
            val length = row.optString("contentLength").toLongOrNull() ?: return@mapNotNull null
            val modified = row.optString("lastModified").toLongOrNull() ?: return@mapNotNull null
            if (length !in 1..(8L * 1024 * 1024 * 1024) || modified <= 0) return@mapNotNull null
            val mime = row.optString("mimeType")
            SabrFormat(row.optInt("itag"), modified, row.optString("xtags"), length,
                row.optString("approxDurationMs").toLongOrNull() ?: fallbackDuration, mime.substringBefore(';'),
                row.optInt("height"), row.optInt("width"), row.optInt("fps"), mime.substringAfter("codecs=\"", "").substringBefore('"').substringBefore(',').trim(), tvHdrType(row),
                row.optJSONObject("audioTrack")?.optString("id").orEmpty().take(100), (row.optJSONObject("audioTrack")?.optString("displayName").orEmpty().ifBlank { "默认音轨" } + " · ${row.optInt("bitrate") / 1000}kbps").take(100),
                row.optJSONObject("audioTrack")?.optString("id").orEmpty().substringBefore('.').take(30))
        }
        if (formats.none { it.height == 0 } || formats.none { it.height > 0 }) return null
        val sessionProof = proof?.takeIf { it.expiresAt > System.currentTimeMillis() }
        val streamingUrl = if (sessionProof == null) url else url.toHttpUrl().newBuilder().setQueryParameter("pot", sessionProof.token).build().toString()
        return SabrConfig(sessionId, streamingUrl, synchronized(clientLock) { requireNotNull(client).getString("clientVersion") }, config, formats, reload = { token ->
            ensureTvProof()
            val updated = sabrConfiguration(playerResponse(id, credential?.invoke() ?: accessToken, token), id, accessToken, sessionId)
                ?: throw IOException("YouTube 高清配置刷新未成功")
            SabrConfig(updated.id, decodeUrl(updated.url), updated.version, updated.ustreamer, updated.formats, updated.reload, updated.poToken, true)
        }, poToken = sessionProof?.bytes ?: byteArrayOf())
    }

    suspend fun selectQuality(option: TvStreamOption, available: List<TvStreamOption>, sabr: SabrConfig? = null): TvPlayback {
        require(option in available && supportedTvQuality(option, appContext, playbackSettings)) { "当前设备不支持所选清晰度" }
        if (option.id.startsWith("sabr-")) {
            val config = requireNotNull(sabr) { "高清播放配置已过期，请重新打开视频" }
            require(config.formats.any { "sabr-${it.itag}" == option.id })
            val refresh = config.poToken.isEmpty() || proof?.expiresAt?.let { it > System.currentTimeMillis() } != true
            val resolved = if (refresh) config.reload("") else config
            val prepared = SabrConfig(resolved.id, if (resolved.urlDecoded) resolved.url else decodeUrl(resolved.url), resolved.version,
                resolved.ustreamer, resolved.formats, resolved.reload, resolved.poToken, true)
            return TvPlayback(option.video, option.audio, option.mime, available, option.id, prepared)
        }
        return decodeMedia(TvPlayback(option.video, option.audio, option.mime, available, option.id, sabr))
    }

    suspend fun selectAudio(media: TvPlayback, audio: TvAudioOption): TvPlayback {
        require(audio in media.audioOptions)
        val height = media.options.firstOrNull { it.id == media.selectedId }?.height ?: 360
        val option = media.options.firstOrNull { it.id == media.selectedId && it.id.startsWith("sabr-") }
            ?: media.options.filter { it.id.startsWith("sabr-") && it.height <= height && supportedTvQuality(it, appContext, playbackSettings) }.maxByOrNull { it.height }
            ?: throw IOException("当前视频没有可与独立音轨合并的视频格式")
        val prepared = selectQuality(option, media.options, media.sabr)
        val config = requireNotNull(prepared.sabr)
        require(config.formats.any { it.height == 0 && it.key == audio.id })
        return prepared.copy(audio = "sabr://${config.id}/${audio.id}")
    }

    private suspend fun decodeUrl(url: String): String {
        val n = url.toHttpUrl().queryParameter("n") ?: return url
        val values = requireNotNull(nDecoder).decode(requireNotNull(playerScript), requireNotNull(playerCode), listOf(n))
        return tvDecodedMediaUrl(url, values)
    }

    fun mediaHttp(): OkHttpClient = mediaClient

    private suspend fun playerScriptText(url: String): String {
        val file = appContext?.let { android.util.AtomicFile(java.io.File(it.cacheDir, "youtube-tv-player-script.json")) }
        if (file != null) withContext(Dispatchers.IO) {
            runCatching { file.openRead().use { JSONObject(it.readBytesBounded(16 * 1024 * 1024).toString(Charsets.UTF_8)) } }
                .getOrNull()?.takeIf { it.optString("url") == url && System.currentTimeMillis() - it.optLong("at") in 0..86_400_000L }
                ?.optString("script")?.takeIf { it.length <= 8 * 1024 * 1024 && tvSignatureTimestamp(it) != null }
        }?.let { return it }
        val script = request(Request.Builder().url(url).header("User-Agent", TV_AGENT).build())
        if (file != null) withContext(Dispatchers.IO) {
            val bytes = JSONObject().put("url", url).put("at", System.currentTimeMillis()).put("script", script).toString().toByteArray()
            if (bytes.size <= 16 * 1024 * 1024) {
                var output: java.io.FileOutputStream? = null
                try { output = file.startWrite(); output.write(bytes); file.finishWrite(output) }
                catch (_: Exception) { output?.let(file::failWrite) }
            }
        }
        return script
    }

    private suspend fun ensureTvProof(): YouTubeTvProof.Result {
        proof?.takeIf { it.expiresAt > System.currentTimeMillis() }?.let { return it }
        val task = synchronized(proofLock) {
            proofJob?.takeIf { it.isActive } ?: proofScope.async {
                require(livingRoomId.isNotBlank() && challengeRequestKey.isNotBlank()) { "电视服务没有提供设备播放验证配置" }
                if (proofServiceKey.isBlank()) {
                    val desktop = request(Request.Builder().url("https://www.youtube.com/").header("User-Agent", WEB_AGENT).build())
                    val module = tvProofModuleUrl(desktop) ?: run {
                        if (appContext != null && appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                            val paths = Regex("<script[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(desktop)
                                .mapNotNull { "https://www.youtube.com/".toHttpUrl().resolve(it.groupValues[1]) }
                                .filter { it.host == "www.youtube.com" }.map { it.encodedPath }.take(20).toList()
                            java.io.File(appContext.filesDir, "youtube-proof-bootstrap-shape.json").writeText(JSONObject()
                                .put("bytes", desktop.length).put("officialScriptPaths", JSONArray(paths)).put("consentMarker", desktop.contains("consent.youtube.com"))
                                .put("challengeMarker", desktop.contains("/sorry/")).toString())
                        }
                        throw IOException("官方网页未提供可识别的播放验证模块")
                    }
                    val script = request(Request.Builder().url(module).header("User-Agent", WEB_AGENT).build())
                    proofServiceKey = tvProofServiceKey(script) ?: throw IOException("官方播放验证模块未提供唯一的服务配置")
                }
                val challenge = call("att/get", JSONObject().put("engagementType", "ENGAGEMENT_TYPE_UNBOUND"))
                val generated = YouTubeTvProof(requireNotNull(appContext)) { url, data ->
                    request(Request.Builder().url(url).header("User-Agent", TV_AGENT).header("Accept", "application/json")
                        .header("Origin", "https://www.youtube.com").header("Referer", "https://www.youtube.com/tv")
                        .apply { if (java.net.URI(url).host == "jnn-pa.googleapis.com" || url == "https://www.youtube.com/api/jnn/v1/GenerateIT") {
                            header("X-Goog-Api-Key", proofServiceKey)
                            header("X-User-Agent", "grpc-web-javascript/0.1")
                        } }
                        .apply { if (data != null) post(data.toRequestBody("application/json+protobuf".toMediaType())) }.build())
                }.generate(challengeRequestKey, livingRoomId, challenge)
                currentCoroutineContext().ensureActive(); proof = generated; generated
            }.also { proofJob = it }
        }
        return task.await()
    }

    private suspend fun decodeMedia(media: TvPlayback): TvPlayback {
        val parameters = listOf(media.video, media.audio).filter { it.isNotBlank() }.mapNotNull { it.toHttpUrl().queryParameter("n") }.distinct()
        if (parameters.isEmpty()) return withMediaProof(media)
        val decoded = (nDecoder ?: throw IOException("YouTube 媒体地址需要电视 n 参数转换器"))
            .decode(requireNotNull(playerScript), requireNotNull(playerCode), parameters)
        val decodedMedia = media.copy(video = tvDecodedMediaUrl(media.video, decoded), audio = tvDecodedMediaUrl(media.audio, decoded))
        return withMediaProof(decodedMedia)
    }

    private fun withMediaProof(media: TvPlayback): TvPlayback {
        val token = proof?.takeIf { it.expiresAt > System.currentTimeMillis() }?.token ?: return media
        fun attach(value: String): String { val url = value.toHttpUrlOrNull() ?: return value
            if (tvMediaUrl(value) == null || !(url.host == "googlevideo.com" || url.host.endsWith(".googlevideo.com")) ||
                !(url.encodedPath == "/videoplayback" || url.encodedPath.startsWith("/videoplayback/"))) return value
            return url.newBuilder().setQueryParameter("pot", token).build().toString() }
        return media.copy(video = attach(media.video), audio = attach(media.audio))
    }

    suspend fun connections(): String = coroutineScope {
        listOf("YouTube 电视服务" to "https://www.youtube.com/tv", "Google 授权服务" to "https://accounts.google.com/.well-known/openid-configuration")
            .map { (name, url) -> async {
                try { request(Request.Builder().url(url).get().build()); "$name：HTTPS 可达（账号及播放未验证）" }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { "$name：${e.message?.take(150) ?: "连接失败"}" }
            } }.awaitAll().joinToString("\n")
    }

    private suspend fun call(endpoint: String, body: JSONObject, accessToken: String = "", accountCatalog: Boolean = false): JSONObject =
        callWithRequestClient(endpoint, body, accessToken, http, accountCatalog)

    private suspend fun callWithRequestClient(endpoint: String, body: JSONObject, accessToken: String, requestClient: OkHttpClient, accountCatalog: Boolean = false): JSONObject {
        val configuration = clientWithRequestClient(requestClient)
        if (endpoint == "att/get") {
            val minimal = JSONObject().put("clientName", configuration.getString("clientName")).put("clientVersion", configuration.getString("clientVersion"))
            configuration.keys().asSequence().toList().forEach(configuration::remove)
            minimal.keys().forEach { key -> configuration.put(key, minimal.get(key)) }
        }
        if (endpoint == "browse") configuration.put("tvAppInfo", JSONObject().put("appQuality", "TV_APP_QUALITY_FULL_ANIMATION").put("zylonLeftNav", true))
        if (endpoint == "player") proof?.takeIf { it.expiresAt > System.currentTimeMillis() }?.let {
            configuration.put("tvAppInfo", JSONObject().put("livingRoomPoTokenId", livingRoomId))
            if (originalVisitor.isNotBlank()) configuration.put("visitorData", originalVisitor)
            body.put("serviceIntegrityDimensions", JSONObject().put("poToken", it.token))
            if (appContext != null && appContext.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
                android.util.Log.d("FreedeskLiveShape", JSONObject().put("playerHasProof", true)
                    .put("playerVisitorMatchesProof", configuration.optString("visitorData") == originalVisitor)
                    .put("hasLivingRoomId", livingRoomId.isNotBlank()).toString())
        }
        body.put("context", JSONObject().put("client", configuration))
        val effectiveToken = youtubeTvEndpointToken(endpoint, body, accessToken, accountCatalog)
        val request = Request.Builder().url("https://www.youtube.com/youtubei/v1/$endpoint?prettyPrint=false")
            .header("User-Agent", TV_AGENT).header("Origin", "https://www.youtube.com")
            .header("X-Youtube-Client-Name", "7").header("X-Youtube-Client-Version", configuration.getString("clientVersion"))
            .apply { configuration.optString("visitorData").takeIf { it.isNotBlank() }?.let { header("X-Goog-Visitor-Id", it) } }
            .apply { if (effectiveToken.isNotBlank()) header("Authorization", "Bearer $effectiveToken") }
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return try {
            val responseText = requestWithClient(request, requestClient)
            withContext(Dispatchers.Default) { JSONObject(responseText) }.also { response ->
                response.optJSONObject("responseContext")?.optString("visitorData")
                    ?.takeIf { it.matches(Regex("[A-Za-z0-9_%=+/-]{1,4096}")) }?.let { synchronized(clientLock) { client?.put("visitorData", it) } }
            }
        } catch (e: org.json.JSONException) { throw IOException("YouTube 返回无法识别的电视协议响应") }
    }

    private suspend fun request(request: Request): String = requestWithClient(request, http)

    private suspend fun requestJson(request: Request): JSONObject {
        val text = request(request)
        return withContext(Dispatchers.Default) { JSONObject(text) }
    }

    private suspend fun requestWithClient(request: Request, requestClient: OkHttpClient): String = suspendCancellableCoroutine { continuation ->
        val trace = YouTubeConnectionTrace()
        val call = requestClient.newBuilder().eventListener(trace).build().newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(IOException("无法连接 YouTube：${youtubeConnectionFailureReason(e, trace.phase)}"))
            }
            override fun onResponse(call: Call, response: Response) {
                val value = runCatching { response.use {
                    val source = it.body?.source() ?: throw IOException("YouTube 返回空响应")
                    // Check the decoded stream, including responses without a Content-Length header.
                    require(!source.request(8L * 1024 * 1024 + 1)) { "文件超过读取上限" }
                    val body = source.buffer.readUtf8()
                    if (!it.isSuccessful) {
                        if (request.url.encodedPath.endsWith("/GenerateIT")) {
                            val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
                            val status = error?.optString("status").orEmpty().takeIf { value -> value.matches(Regex("[A-Z_]{1,80}")) }.orEmpty()
                            val details = error?.optJSONArray("details")
                            val reason = (0 until (details?.length() ?: 0)).mapNotNull { index -> details?.optJSONObject(index)?.optString("reason") }
                                .firstOrNull { value -> value.matches(Regex("[A-Z_]{1,80}")) }.orEmpty()
                            val known = listOf("API_KEY_SERVICE_BLOCKED", "API_KEY_INVALID", "API_KEY_HTTP_REFERRER_BLOCKED", "PERMISSION_DENIED", "INVALID_ARGUMENT", "UNAUTHENTICATED", "SERVICE_DISABLED")
                                .filter { value -> body.contains("\"$value\"") }.joinToString(" ")
                            throw IOException("电视播放验证 HTTP ${it.code} $status $reason $known".trim())
                        }
                        throw youtubeTvHttpFailure(request.url.encodedPath, it.code, body, request.header("Authorization") != null)
                    }
                    body
                } }
                if (continuation.isActive) value.fold(continuation::resume, continuation::resumeWithException)
            }
        })
    }
    override fun close() { proofScope.cancel(); proof = null; synchronized(channelRecords) { channelRecords.clear() }; closeYouTubeHttp(http); client = null; playerScript = null; signatureTimestamp = null; playerCode = null; nDecoder?.clear() }
    companion object {
        const val WEB_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        const val TV_AGENT = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)"
    }
}

/** Read only the official anonymous frontend's public service configuration, never execute its module. */
internal fun tvProofModuleUrl(html: String): String? {
    val urls = Regex("<script[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).findAll(html).map { it.groupValues[1] }
    return urls.mapNotNull { "https://www.youtube.com/".toHttpUrl().resolve(it) }.firstOrNull {
        it.scheme == "https" && it.host == "www.youtube.com" && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
            it.encodedPath.startsWith("/s/_/ytmainappweb/_/js/") && it.encodedPath.substringAfterLast("/m=").split(',').any { name -> name in setOf("kevlar_base_module", "base") }
    }?.let { val base = if (it.encodedPath.substringAfterLast("/m=").split(',').contains("kevlar_base_module")) "kevlar_base_module" else "base"
        it.newBuilder().encodedPath(it.encodedPath.substringBeforeLast("/m=") + "/m=$base").query(null).fragment(null).build().toString() }
}

internal fun tvProofServiceKey(script: String): String? {
    if (!script.contains("google.internal.waa.v1.Waa/GenerateIT")) return null
    val headers = Regex("\\.setRequestHeader\\([\"']X-Goog-Api-Key[\"'],\\s*[\"']([A-Za-z0-9_-]{20,100})[\"']\\)", RegexOption.IGNORE_CASE)
    return headers.findAll(script).filter { match ->
        script.substring(match.range.last + 1, minOf(script.length, match.range.last + 256)).contains("application/json+protobuf")
    }.map { it.groupValues[1] }.distinct().toList().singleOrNull()
}

internal fun tvConfigurationString(source: String, key: String): String? {
    val literal = Regex("\"${Regex.escape(key)}\"\\s*:\\s*(\"(?:\\\\.|[^\"\\\\])*\")").find(source)?.groupValues?.get(1) ?: return null
    return runCatching { JSONArray("[$literal]").getString(0) }.getOrNull()
}

internal data class TvPlayback(val video: String, val audio: String = "", val mime: String = "",
    val options: List<TvStreamOption> = emptyList(), val selectedId: String = "", val sabr: SabrConfig? = null,
    val videoId: String = "", val captions: List<TvCaption> = emptyList(), val audioOptions: List<TvAudioOption> = emptyList(),
    val chapters: List<TvChapter> = emptyList(), val description: String = "", val channelId: String = "", val channelTitle: String = "", val storyboard: TvStoryboard? = null, val live: Boolean = false)

internal data class TvStreamOption(val id: String, val label: String, val height: Int, val video: String,
    val audio: String = "", val mime: String = "", val width: Int = 0, val fps: Int = 0, val codecs: String = "", val hdr: String = "")

internal fun tvHdrType(row: JSONObject): String = when (row.optJSONObject("colorInfo")?.optString("transferCharacteristics")) {
    "COLOR_TRANSFER_CHARACTERISTICS_SMPTEST2084" -> "HDR10"
    "COLOR_TRANSFER_CHARACTERISTICS_ARIB_STD_B67" -> "HLG"
    else -> ""
}
internal fun tvQualityLabel(height: Int, fps: Int, hdr: String) = "${height}p${if (fps > 30) fps.toString() else ""}${if (hdr.isNotBlank()) " $hdr" else ""}"
internal fun tvQualityGroup(option: TvStreamOption) = Triple(option.height, if (option.fps > 30) option.fps else 0, option.hdr)
internal fun tvColorTransferMatches(hdr: String, transfer: Int?): Boolean = when (hdr) {
    "HDR10" -> transfer == androidx.media3.common.C.COLOR_TRANSFER_ST2084
    "HLG" -> transfer == androidx.media3.common.C.COLOR_TRANSFER_HLG
    else -> transfer !in listOf(androidx.media3.common.C.COLOR_TRANSFER_ST2084, androidx.media3.common.C.COLOR_TRANSFER_HLG)
}

internal fun supportedTvQuality(option: TvStreamOption, context: android.content.Context? = null, playbackSettings: YouTubeSettings? = null): Boolean {
    if (option.height == 0) return true
    if (context == null) return false
    var hdmiDecoderNames: Set<String>? = null
    if (option.hdr.isNotBlank()) {
        if (android.os.Build.VERSION.SDK_INT < 24) return false
        val display = (context.getSystemService(android.content.Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager)?.getDisplay(0)
        val needed = if (option.hdr == "HLG") android.view.Display.HdrCapabilities.HDR_TYPE_HLG else android.view.Display.HdrCapabilities.HDR_TYPE_HDR10
        if (display == null) return false
        val reported = display.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()
        if (needed !in reported) {
            if (reported.isNotEmpty() || !(playbackSettings ?: YouTubeSettings(context.applicationContext)).hdmiHdrCompatibilityEnabled() ||
                needed !in readYouTubeHdmiHdrTypes()) return false
            hdmiDecoderNames = youtubeHdmiHdrDecoderNames(option)
            if (hdmiDecoderNames.isEmpty()) return false
        }
    }
    val mime = when {
        option.codecs.startsWith("avc") -> "video/avc"
        option.codecs.startsWith("vp09") || option.codecs.startsWith("vp9") -> "video/x-vnd.on2.vp9"
        option.codecs.startsWith("av01") -> "video/av01"
        option.codecs.startsWith("hvc") || option.codecs.startsWith("hev") -> "video/hevc"
        else -> return true
    }
    val format = androidx.media3.common.Format.Builder().setSampleMimeType(mime).setCodecs(option.codecs)
        .apply { if (option.width > 0) setWidth(option.width); if (option.height > 0) setHeight(option.height); if (option.fps > 0) setFrameRate(option.fps.toFloat()) }
        .apply { if (option.hdr.isNotBlank()) setColorInfo(androidx.media3.common.ColorInfo.Builder()
            .setColorSpace(androidx.media3.common.C.COLOR_SPACE_BT2020).setColorRange(androidx.media3.common.C.COLOR_RANGE_LIMITED)
            .setColorTransfer(if (option.hdr == "HLG") androidx.media3.common.C.COLOR_TRANSFER_HLG else androidx.media3.common.C.COLOR_TRANSFER_ST2084).build()) }.build()
    val acceptedDecoders = hdmiDecoderNames
    return runCatching { androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(mime, false, false)
        .any { (acceptedDecoders == null || it.name in acceptedDecoders) && it.isFormatSupported(format) } }.getOrDefault(false)
}
internal fun tvMediaPlaybackNonce(value: String, nonce: String): String {
    if (value.isBlank()) return value
    val url = value.toHttpUrlOrNull() ?: return value
    if (tvMediaUrl(value) == null || !(url.host == "googlevideo.com" || url.host.endsWith(".googlevideo.com")) ||
        !(url.encodedPath == "/videoplayback" || url.encodedPath.startsWith("/videoplayback/"))) return value
    require(nonce.matches(Regex("[A-Za-z0-9_-]{16}")))
    if (url.queryParameter("cpn") != null) return value
    return url.newBuilder().setQueryParameter("cpn", nonce).build().toString()
}

internal fun tvDecodedMediaUrl(value: String, decoded: Map<String, String>): String {
    if (value.isBlank()) return value
    require(tvMediaUrl(value) != null)
    val url = value.toHttpUrl()
    val n = url.queryParameter("n") ?: return value
    val replacement = decoded[n] ?: throw IOException("YouTube 媒体地址缺少已转换的 n 参数")
    require(replacement.matches(Regex("[A-Za-z0-9_-]{1,4096}")))
    return url.newBuilder().setQueryParameter("n", replacement).build().toString()
}

/** Read public configuration only. Never execute downloaded JavaScript or fetch arbitrary script hosts. */
internal fun tvPlayerScriptUrl(html: String): String? {
    val configured = Regex("\"(?:PLAYER_JS_URL|jsUrl)\"\\s*:\\s*(\"(?:\\\\.|[^\"\\\\])*\")")
        .findAll(html).mapNotNull { runCatching { JSONArray("[${it.groupValues[1]}]").getString(0) }.getOrNull() }
    val scripts = org.jsoup.Jsoup.parse(html).select("script[src]").asSequence().map { it.attr("src") }
    return (configured + scripts).mapNotNull { raw -> runCatching {
        val uri = URI("https://www.youtube.com/tv").resolve(raw)
        uri.toString().takeIf { uri.scheme == "https" && uri.host == "www.youtube.com" && uri.userInfo == null &&
            uri.port in listOf(-1, 443) && uri.rawPath.startsWith("/s/player/") && uri.rawQuery == null && uri.rawFragment == null }
    }.getOrNull() }.firstOrNull()
}

internal fun tvSignatureTimestamp(script: String): Int? = sequenceOf("signatureTimestamp", "sts").mapNotNull { key ->
    Regex("(?<![A-Za-z0-9_$])[\"']?$key[\"']?\\s*[:=]\\s*(\\d{5,8})(?!\\d)")
        .find(script)?.groupValues?.get(1)?.toIntOrNull()
}.firstOrNull()

internal fun tvLivingRoomPlayerScriptUrl(config: String): String? {
    var visited = 0
    fun find(value: Any?, depth: Int): String? {
        if (depth > 20 || ++visited > 10_000) return null
        return when (value) {
            is JSONObject -> {
                if (value.has("WEB_PLAYER_CONTEXT_CONFIG_ID_LIVING_ROOM_WATCH")) {
                    val url = value.optJSONObject("WEB_PLAYER_CONTEXT_CONFIG_ID_LIVING_ROOM_WATCH")?.optString("jsUrl").orEmpty()
                    tvPlayerScriptUrl(JSONObject().put("jsUrl", url).toString())
                } else value.keys().asSequence().mapNotNull { find(value.opt(it), depth + 1) }.firstOrNull()
            }
            is JSONArray -> (0 until value.length()).asSequence().mapNotNull { find(value.opt(it), depth + 1) }.firstOrNull()
            else -> null
        }
    }
    return runCatching { find(JSONObject(config.substring(config.indexOf('{'))), 0) }.getOrNull()
}

/** Only stage labels and enum-like server reasons leave the transport, never URLs or response text. */
internal enum class YouTubeFailureStage { PUBLIC_CATALOG, ACCOUNT_CATALOG, SUBSCRIPTIONS, METADATA, PLAYBACK_INFO, PLAYBACK_PROOF }
internal class YouTubeHttpFailure(val stage: YouTubeFailureStage, val endpoint: String, val httpCode: Int,
    val reasons: List<String>, message: String) : IOException(message) {
    val needsPlaybackAuthorization get() = stage == YouTubeFailureStage.PLAYBACK_INFO && httpCode in setOf(401, 403) &&
        reasons.any { it in setOf("ACCESS_TOKEN_SCOPE_INSUFFICIENT", "INSUFFICIENT_PERMISSIONS") }
}
internal fun youtubeTvEndpointToken(endpoint: String, body: JSONObject, token: String, accountCatalog: Boolean = false): String =
    if (endpoint in setOf("browse", "search") && !accountCatalog && body.optString("browseId") != "FEsubscriptions") "" else token

internal fun youtubeTvHttpFailure(path: String, code: Int, body: String, authenticated: Boolean = false): YouTubeHttpFailure {
    val stage = when (path) {
        "/youtubei/v1/player" -> "播放解析"
        "/youtubei/v1/search" -> "搜索目录"
        "/youtubei/v1/browse" -> "首页/频道目录"
        "/youtube/v3/search" -> "搜索目录"
        "/youtube/v3/playlistItems" -> "播放列表目录"
        "/youtube/v3/channels" -> "频道信息"
        "/youtube/v3/subscriptions" -> "订阅目录"
        "/youtube/v3/videos" -> "视频元信息"
        else -> "电视客户端配置"
    }
    val error = runCatching { JSONObject(body).optJSONObject("error") }.getOrNull()
    val reasons = mutableListOf<String>()
    error?.optString("status")?.let { reasons += it }
    error?.optJSONArray("details")?.let { details -> repeat(details.length().coerceAtMost(20)) {
        details.optJSONObject(it)?.optString("reason")?.let(reasons::add)
    } }
    val apiReasons = mapOf("quotaExceeded" to "QUOTA_EXCEEDED", "dailyLimitExceeded" to "DAILY_LIMIT_EXCEEDED",
        "rateLimitExceeded" to "RATE_LIMIT_EXCEEDED", "userRateLimitExceeded" to "USER_RATE_LIMIT_EXCEEDED",
        "insufficientPermissions" to "INSUFFICIENT_PERMISSIONS", "forbidden" to "FORBIDDEN", "invalidPageToken" to "INVALID_PAGE_TOKEN")
    error?.optJSONArray("errors")?.let { errors -> repeat(errors.length().coerceAtMost(20)) {
        apiReasons[errors.optJSONObject(it)?.optString("reason")]?.let(reasons::add)
    } }
    val safe = reasons.filter { it.matches(Regex("[A-Z][A-Z0-9_]{1,79}")) }.distinct().take(3)
    val failureStage = when {
        path.endsWith("/player") -> YouTubeFailureStage.PLAYBACK_INFO
        path.endsWith("/GenerateIT") -> YouTubeFailureStage.PLAYBACK_PROOF
        path.endsWith("/subscriptions") -> YouTubeFailureStage.SUBSCRIPTIONS
        path.endsWith("/videos") || path.endsWith("/channels") -> YouTubeFailureStage.METADATA
        authenticated -> YouTubeFailureStage.ACCOUNT_CATALOG
        else -> YouTubeFailureStage.PUBLIC_CATALOG
    }
    return YouTubeHttpFailure(failureStage, path, code, safe,
        "YouTube $stage HTTP $code" + if (safe.isEmpty()) "" else "（${safe.joinToString(" / ")}）")
}

internal fun tvMediaUrl(value: String): String? = runCatching {
    val uri = URI(value)
    val host = uri.host.orEmpty().lowercase()
    value.takeIf { uri.scheme == "https" && uri.userInfo == null && uri.port in listOf(-1, 443) &&
        (host == "googlevideo.com" || host.endsWith(".googlevideo.com") || host == "www.youtube.com") }
}.getOrNull()

internal fun parseTvPlayback(json: JSONObject): TvPlayback {
    val status = json.optJSONObject("playabilityStatus")
    if (status?.optString("status") != "OK") throw IOException("YouTube 无法播放：${status?.optString("reason")?.take(240).orEmpty().ifBlank { "未获得播放许可" }}")
    val streams = json.optJSONObject("streamingData") ?: throw IOException("YouTube 未返回视频流")
    fun formats(key: String) = streams.optJSONArray(key)?.let { array -> (0 until array.length().coerceAtMost(300)).mapNotNull(array::optJSONObject) }.orEmpty()
    val combined = formats("formats").filter { it.has("audioQuality") && tvMediaUrl(it.optString("url")) != null }
    val adaptive = formats("adaptiveFormats").filter { tvMediaUrl(it.optString("url")) != null }
    val audio = adaptive.filter { it.optString("mimeType").startsWith("audio/") }
        .maxWithOrNull(compareBy<JSONObject> { if (it.optString("mimeType").startsWith("audio/mp4")) 1 else 0 }.thenBy { it.optInt("bitrate") })
    fun option(row: JSONObject, id: String, separateAudio: String): TvStreamOption {
        val type = row.optString("mimeType")
        return TvStreamOption(id, if (row.optInt("height") > 0) tvQualityLabel(row.optInt("height"), row.optInt("fps"), tvHdrType(row)) else row.optString("qualityLabel").take(40).ifBlank {
            row.optInt("height").takeIf { it > 0 }?.let { "${it}p" } ?: "原始画质"
        }, row.optInt("height"), row.getString("url"), separateAudio, type.substringBefore(';'),
            row.optInt("width"), row.optInt("fps"), type.substringAfter("codecs=\"", "").substringBefore('"').substringBefore(',').trim(), tvHdrType(row))
    }
    val options = (combined.mapIndexed { index, row -> option(row, "combined-${row.optString("itag").ifBlank { index.toString() }}", "") } +
        if (audio == null) emptyList() else adaptive.filter { it.optString("mimeType").startsWith("video/") && it.optInt("height") in 1..2160 }
            .mapIndexed { index, row -> option(row, "adaptive-${row.optString("itag").ifBlank { index.toString() }}", audio.getString("url")) })
        .sortedWith(compareByDescending<TvStreamOption> { it.height }.thenBy { if (it.codecs.startsWith("avc")) 0 else if (it.codecs.startsWith("vp")) 1 else 2 }.thenBy { it.fps })
    for ((key, mime) in listOf("hlsManifestUrl" to "application/x-mpegURL", "dashManifestUrl" to "application/dash+xml")) {
        tvMediaUrl(streams.optString(key))?.let { url ->
            val manifest = TvStreamOption("manifest", "自动（源内自适应）", 0, url, mime = mime)
            return TvPlayback(url, mime = mime, options = listOf(manifest) + options, selectedId = manifest.id)
        }
    }
    val selected = options.firstOrNull { it.id.startsWith("combined-") } ?: options.firstOrNull { it.height <= 1080 }
    if (selected != null) return TvPlayback(selected.video, selected.audio, selected.mime, options, selected.id)
    throw IOException("该视频需要尚未适配的签名或播放证明，未获取可用媒体地址")
}

internal fun youtubePlaylistItemsUrl(id: String, cursor: String): HttpUrl {
    require(youtubePlaylistId(id) == id && cursor.length <= 4096)
    return HttpUrl.Builder().scheme("https").host("www.googleapis.com").addPathSegments("youtube/v3/playlistItems")
        .addQueryParameter("part", "snippet,contentDetails").addQueryParameter("playlistId", id).addQueryParameter("maxResults", "50")
        .apply { if (cursor.isNotBlank()) addQueryParameter("pageToken", cursor) }.build()
}

private fun boundedTvApiPage(json: JSONObject, section: String): YouTubePage {
    val token = json.optString("nextPageToken")
    require(token.length <= 4096) { "YouTube 目录续页超过处理上限" }
    val rows = json.optJSONArray("items") ?: JSONArray()
    val bounded = JSONArray()
    for (index in 0 until rows.length().coerceAtMost(50)) bounded.put(rows.opt(index))
    return parseYouTubePage(JSONObject().put("items", bounded), section).copy(next = token)
}

internal fun parseTvSearchPage(json: JSONObject, type: String): YouTubePage {
    require(type in setOf("video", "channel", "playlist"))
    val page = boundedTvApiPage(json, "search")
    return page.copy(items = page.items.filter { item -> item.kind == type && when (type) {
        "video" -> isYouTubeVideoId(item.id)
        "channel" -> youtubeChannelIdPattern.matches(item.id)
        else -> youtubePlaylistId(item.id) == item.id
    } }.map { if (it.kind == "channel") it.copy(channelId = it.id) else it })
}

internal fun parseTvPlaylistPage(json: JSONObject): YouTubePage {
    val rows = json.optJSONArray("items") ?: JSONArray(); val videos = JSONArray()
    for (index in 0 until rows.length().coerceAtMost(50)) {
        val row = rows.optJSONObject(index) ?: continue
        val snippet = row.optJSONObject("snippet") ?: continue
        val resource = snippet.optJSONObject("resourceId") ?: continue
        val video = resource.optString("videoId")
        if (youtubeVideoId(video) != video || resource.optString("kind").let { it.isNotBlank() && it != "youtube#video" }) continue
        // snippet.publishedAt is the time added to the playlist, not the video's publication.
        videos.put(JSONObject().put("snippet", JSONObject(snippet.toString()).put("publishedAt",
            row.optJSONObject("contentDetails")?.optString("videoPublishedAt").orEmpty().take(100))))
    }
    return boundedTvApiPage(JSONObject().put("items", videos).put("nextPageToken", json.optString("nextPageToken")), "playlistItems")
}

private val tvCatalogPreviewWrappers = listOf("playlistRenderer", "gridPlaylistRenderer", "compactPlaylistRenderer", "pivotPlaylistRenderer",
    "musicTwoRowItemRenderer", "gridRadioRenderer", "pivotRadioRenderer", "compactRadioRenderer", "radioRenderer")
private val tvCatalogIgnoredKeys = setOf("responseContext", "frameworkUpdates", "trackingParams", "loggingDirectives")
private val tvCatalogDateLabel = Regex("前|ago|Streamed|首播|发布|\\d{4}[-/年]")
private val tvCatalogViewsLabel = Regex("观看|播放|views?|watching", RegexOption.IGNORE_CASE)

/** Bounded renderer traversal: TV tiles and standard grid/search renderers, deduplicated per page. */
internal fun parseTvCatalog(json: JSONObject, checkActive: () -> Unit = {}): YouTubePage {
    checkActive()
    json.optJSONObject("error")?.let { throw IOException("YouTube 目录服务返回错误（${it.optInt("code")}）") }
    val items = linkedMapOf<String, YouTubeItem>(); var token = ""; var visited = 0
    var notice = ""
    fun text(record: JSONObject?): String = record?.optString("simpleText").orEmpty().ifBlank { record?.optString("content").orEmpty() }.ifBlank {
        val runs = record?.optJSONArray("runs") ?: return@ifBlank ""
        (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
    }
    fun visit(value: Any?, depth: Int) {
        checkActive()
        if (value !is JSONObject && value !is JSONArray) return
        if (depth > 96 || ++visited > 100_000) throw IOException("YouTube 目录结构超过处理上限（层级 $depth，节点 $visited）")
        when (value) {
            is JSONObject -> {
                if (tvCatalogPreviewWrappers.any { value.has(it) }) return
                val type = value.optString("contentType")
                val lockup = value.optJSONObject("lockupViewModel")
                val lockupType = lockup?.optString("contentType")
                val music = if (type == "LOCKUP_CONTENT_TYPE_MUSIC") value else lockup.takeIf { lockupType == "LOCKUP_CONTENT_TYPE_MUSIC" }
                if (music != null) {
                    val parsed = parseTvSearchCatalog(JSONObject().put("contents", JSONObject().put("lockupViewModel", music)), "video", checkActive)
                    parsed.items.forEach { if (items.size < 150) items.putIfAbsent(it.id, it) }
                    return // Invalid music cards are also leaves; their menu/previews must not become videos.
                }
                if (lockupType == "LOCKUP_CONTENT_TYPE_PLAYLIST" ||
                    type == "LOCKUP_CONTENT_TYPE_PLAYLIST" || type == "TILE_CONTENT_TYPE_PLAYLIST") return
                value.optJSONObject("feedNudgeRenderer")?.let { nudge ->
                    notice = listOf(text(nudge.optJSONObject("title")), text(nudge.optJSONObject("subtitle")))
                        .filter { it.isNotBlank() }.joinToString(" · ").take(500)
                }
                val id = value.optString("videoId").ifBlank {
                    val watch = value.optJSONObject("onSelectCommand")?.optJSONObject("watchEndpoint")
                        ?: value.optJSONObject("onTap")?.optJSONObject("innertubeCommand")?.optJSONObject("reelWatchEndpoint")
                        ?: value.optJSONObject("navigationEndpoint")?.optJSONObject("reelWatchEndpoint")
                    watch?.optString("videoId").orEmpty()
                }.ifBlank {
                    if (type == "LOCKUP_CONTENT_TYPE_VIDEO" || type == "LOCKUP_CONTENT_TYPE_CHANNEL") value.optString("contentId") else ""
                }
                val channelItem = type == "LOCKUP_CONTENT_TYPE_CHANNEL" && youtubeChannelIdPattern.matches(id)
                val eligible = items.size < 150 && (isYouTubeVideoId(id) || channelItem)
                val metadata = if (eligible) value.optJSONObject("metadata") else null
                val lockupMetadata = metadata?.optJSONObject("lockupMetadataViewModel")
                val title = if (eligible) text(value.optJSONObject("title"))
                    .ifBlank { text(value.optJSONObject("overlayMetadata")?.optJSONObject("primaryText")) }
                    .ifBlank { text(metadata?.optJSONObject("tileMetadataRenderer")?.optJSONObject("title")) }
                    .ifBlank { text(lockupMetadata?.optJSONObject("title")) } else ""
                if (title.isNotBlank()) {
                    val thumbs = value.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                        ?: value.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                        ?: value.optJSONArray("thumbnail")
                        ?: value.optJSONObject("contentImage")?.optJSONObject("thumbnailViewModel")?.optJSONObject("image")?.optJSONArray("sources")
                    val image = thumbs?.optJSONObject(thumbs.length() - 1)?.optString("url").orEmpty().let { if (it.startsWith("//")) "https:$it" else it }
                    val author = text(value.optJSONObject("shortBylineText")).ifBlank {
                        text(lockupMetadata?.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")?.optJSONArray("metadataRows")
                            ?.optJSONObject(0)?.optJSONArray("metadataParts")?.optJSONObject(0)?.optJSONObject("text"))
                    }
                    val metadataRows = lockupMetadata?.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")?.optJSONArray("metadataRows")
                    val labels = mutableListOf<String>()
                    if (metadataRows != null) for (row in 0 until metadataRows.length().coerceAtMost(10)) {
                        val cells = metadataRows.optJSONObject(row)?.optJSONArray("metadataParts") ?: continue
                        for (cell in 0 until cells.length().coerceAtMost(10)) text(cells.optJSONObject(cell)?.optJSONObject("text"))
                            .takeIf { it.isNotBlank() }?.let(labels::add)
                    }
                    val published = text(value.optJSONObject("publishedTimeText")).ifBlank {
                        labels.firstOrNull(tvCatalogDateLabel::containsMatchIn).orEmpty()
                    }
                    val views = text(value.optJSONObject("viewCountText")).ifBlank {
                        labels.firstOrNull(tvCatalogViewsLabel::containsMatchIn).orEmpty()
                    }
                    val description = text(value.optJSONObject("descriptionSnippet"))
                    items[id] = YouTubeItem(id, title.take(300), author.take(200), channelId = if (channelItem) id else "",
                        kind = if (channelItem) "channel" else "video", thumbnail = image.takeIf { it.startsWith("https://") }.orEmpty(),
                        published = published.take(120), views = views.take(120), description = description.take(1000))
                    return // A complete card's nested commands and tracking data are not more cards.
                }
                if (token.isBlank()) token = value.optJSONObject("continuationCommand")?.optString("token").orEmpty()
                    .ifBlank { value.optJSONObject("nextContinuationData")?.optString("continuation").orEmpty() }.take(16384)
                value.keys().forEach { key ->
                    if (key !in tvCatalogIgnoredKeys) visit(value.opt(key), depth + 1)
                }
            }
            is JSONArray -> for (index in 0 until value.length()) visit(value.opt(index), depth + 1)
        }
    }
    visit(json, 0)
    return YouTubePage(items.values.toList(), token, notice)
}

/** Only short/reel shelves, never full-length subscription videos. */
internal fun tvShortsCatalog(response: JSONObject): YouTubePage {
    val shelves = JSONArray(); var budget = 0
    fun visit(value: Any?, depth: Int) {
        if (depth > 40 || ++budget > 30000) return
        when (value) {
            is JSONObject -> value.keys().forEach { key ->
                if (key.contains("short", true) || key.contains("reel", true)) shelves.put(value.opt(key))
                else visit(value.opt(key), depth + 1)
            }
            is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), depth + 1)
        }
    }
    visit(response, 0)
    val page = parseTvCatalog(JSONObject().put("contents", shelves))
    return page.copy(notice = if (page.items.isEmpty()) "服务未返回可展示的订阅短视频" else page.notice)
}

internal fun parseReelCatalog(response: JSONObject, checkActive: () -> Unit = {}): YouTubePage {
    val ids = linkedSetOf<String>(); var token = ""; var budget = 0
    fun visit(value: Any?, depth: Int) {
        checkActive()
        if (depth > 40 || ++budget > 30000) return
        when (value) {
            is JSONObject -> {
                val id = value.optString("videoId")
                if (ids.size < 150 && isYouTubeVideoId(id)) ids.add(id)
                if (token.isBlank()) token = value.optString("sequenceContinuation").ifBlank { value.optString("sequenceParams") }.take(16000)
                value.keys().forEach { visit(value.opt(it), depth + 1) }
            }
            is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), depth + 1)
        }
    }
    visit(response, 0)
    response.optJSONObject("continuationEndpoint")?.optJSONObject("continuationCommand")?.takeIf { it.optString("request") == "CONTINUATION_REQUEST_TYPE_REEL_WATCH_SEQUENCE" }?.optString("token")?.takeIf { it.isNotBlank() && it.length <= 16000 }?.let { token = it }
    return YouTubePage(ids.map { YouTubeItem(it, "YouTube Shorts", thumbnail = "https://i.ytimg.com/vi/$it/hqdefault.jpg") },
        if (token.isBlank()) "" else "shorts:$token", if (ids.isEmpty()) "服务未返回可展示的短视频" else "")
}

internal fun tvIsLive(response: JSONObject): Boolean {
    val details = response.optJSONObject("videoDetails") ?: return false
    return details.optBoolean("isLive") || response.optJSONObject("microformat")?.optJSONObject("playerMicroformatRenderer")?.optJSONObject("liveBroadcastDetails")?.optBoolean("isLiveNow") == true ||
        details.optBoolean("isLiveContent") && details.optString("lengthSeconds") == "0"
}

internal fun tvLiveStreamCompatible(option: TvStreamOption): Boolean {
    if (option.mime.lowercase() in setOf("application/x-mpegurl", "application/dash+xml")) return true
    if (option.mime != "video/mp4" || option.video.startsWith("sabr:") || option.video.isBlank()) return false
    val audioMime = option.audio.toHttpUrlOrNull()?.queryParameter("mime")
    return option.audio.isBlank() || audioMime == null || audioMime == "audio/mp4"
}

