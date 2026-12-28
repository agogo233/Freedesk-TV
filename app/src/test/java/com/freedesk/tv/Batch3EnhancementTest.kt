package com.freedesk.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 阶段 3（模块 1、2、3、5）核心功能纯 JVM 单元测试：
 * - 模块 5：搜索热门榜单解析、搜索源禁用持久化编码与过滤；
 * - 模块 1：CloudMediaMatcher（视频/蓝光 ISO/同目录字幕匹配）、AList v3 列表与直链解析、阿里/123 网盘配置卡；
 * - 模块 2：PairingServer 远程推流 / 远程搜片 / 虚拟遥控鉴权与安全边界；
 * - 模块 3：DlnaReceiver SSDP 匹配、SOAP SetAVTransportURI 解析与时间格式互转。
 */
class Batch3EnhancementTest {

    @Test
    fun searchEnhancementsParsesDoubanHotTitlesAndFiltersDisabledSources() {
        val sample = """
            {"subjects":[
              {"title":"沙丘2 特别版"},
              {"title":"哪吒之魔童闹海"},
              {"title":"哪吒之魔童闹海"},
              {"title":"A"},
              {"title":"奥本海默"}
            ]}
        """.trimIndent()
        val titles = SearchEnhancements.parseDoubanHotTitles(sample, limit = 10)
        assertEquals(listOf("沙丘2", "哪吒之魔童闹海", "奥本海默"), titles)
        assertTrue(SearchEnhancements.FALLBACK_HOT_TERMS.size >= 10)

        val rawDisabled = SearchEnhancements.encodeDisabledSourceIds(setOf("src-b", " src-a ", "", "src-b"))
        assertEquals("src-a,src-b", rawDisabled)
        assertEquals(setOf("src-a", "src-b"), SearchEnhancements.parseDisabledSourceIds(rawDisabled))

        val sources = listOf(
            Source(id = "src-a", name = "慢速源", kind = 1, url = "https://a.example/api", enabled = true),
            Source(id = "src-b", name = "被屏蔽源", kind = 1, url = "https://b.example/api", enabled = true),
            Source(id = "src-c", name = "4K 秒播源", kind = 1, url = "https://c.example/api", enabled = true),
            Source(id = "src-d", name = "不可搜源", kind = 1, url = "https://d.example/api", enabled = true, siteConfig = """{"searchable":0}"""),
        )
        val filtered = SearchEnhancements.filterEnabledSearchSources(sources, setOf("src-a", "src-b"))
        assertEquals(listOf("src-c"), filtered.map { it.id })
    }

    @Test
    fun cloudDriveZoneMatchesSubtitlesAndParsesAlistAndPanSpecs() {
        assertTrue(CloudMediaMatcher.isVideo("Dune.Part.Two.2160p.DV.mkv"))
        assertTrue(CloudMediaMatcher.isVideo("Avatar.2009.BDMV.iso"))
        assertTrue(CloudMediaMatcher.isBlurayIso("Avatar.2009.BDMV.iso"))
        assertFalse(CloudMediaMatcher.isVideo("cover.jpg"))
        assertTrue(CloudMediaMatcher.isSubtitle("Dune.Part.Two.2160p.DV.chs.ass"))

        val siblings = listOf(
            "Dune.Part.Two.2160p.DV.mkv",
            "Dune.Part.Two.2160p.DV.eng.srt",
            "Dune.Part.Two.2160p.DV.chs.ass",
            "Other.Movie.srt",
        )
        assertEquals(
            "Dune.Part.Two.2160p.DV.chs.ass",
            CloudMediaMatcher.matchCompanionSubtitle("Dune.Part.Two.2160p.DV.mkv", siblings),
        )

        assertEquals("http://192.168.1.10:5244", AlistClient.normalizeBaseUrl("192.168.1.10:5244/"))
        assertEquals("/电影/4K", AlistClient.joinPath("/电影", "4K"))
        assertEquals("/电影", AlistClient.parentPath("/电影/4K"))
        assertEquals("/", AlistClient.parentPath("/电影"))
        assertEquals(
            "http://192.168.1.10:5244/d/%E7%94%B5%E5%BD%B1/demo%204k.mkv?sign=abc%3D1",
            AlistClient.buildDownloadUrl("192.168.1.10:5244", "/电影/demo 4k.mkv", "", "abc=1"),
        )
        assertEquals(
            "https://cdn.example/raw.mkv",
            AlistClient.buildDownloadUrl("192.168.1.10:5244", "/电影/demo.mkv", "https://cdn.example/raw.mkv", "ignored"),
        )

        val listJson = """
            {"code":200,"message":"success","data":{"content":[
              {"name":"b.mkv","is_dir":false,"size":2147483648,"sign":"s1"},
              {"name":"4K合集","is_dir":true,"size":0},
              {"name":"a.iso","is_dir":false,"size":42949672960,"raw_url":"https://dl.example/a.iso"}
            ]}}
        """.trimIndent()
        val entries = AlistClient.parseListResponse(listJson, "/Movies")
        assertEquals(3, entries.size)
        assertTrue(entries[0].isDir)
        assertEquals("4K合集", entries[0].name)
        assertEquals("/Movies/4K合集", entries[0].path)
        assertEquals("a.iso", entries[1].name)

        val getJson = """{"code":200,"data":{"raw_url":"https://cdn.example/real.mp4","sign":""}}"""
        assertEquals("https://cdn.example/real.mp4", AlistClient.parseGetRawUrl(getJson, "http://127.0.0.1:5244", "/a.mp4"))

        // 核验网盘配置中心已包含阿里云盘与 123 云盘
        val ids = PAN_PROVIDER_SPECS.map { it.id }.toSet()
        assertTrue("ali" in ids)
        assertTrue("pan123" in ids)
    }

    @Test
    fun pairingServerRemoteAssistantValidatesAuthAndDispatchesActions() {
        val server = PairingServer()
        var played: Pair<String, String>? = null
        var searched: String? = null
        var keySent: String? = null
        server.onRemotePlay = { u, t -> played = u to t }
        server.onRemoteSearch = { q -> searched = q }
        server.onRemoteKey = { k -> keySent = k }

        val clientIp = "192.168.1.88"
        try {
            val port = server.start(ttlMs = 15 * 60_000L)
            assertTrue(port > 0)
            assertTrue(server.remainingMs() > 10 * 60_000L)

            // 未授权设备一律 403，并在电视端生成一次授权的待确认请求（同设备去重），不可借用其他 IP
            val (denied, _) = server.handleRemoteKey(server.nonce, server.shortCode, clientIp, "HOME")
            assertEquals(403, denied)
            assertNull(keySent)
            val authReq = server.pending.single { it.kind == PairingPayloadKind.REMOTE_AUTH }
            assertEquals(clientIp, authReq.sourceAddress)
            assertEquals(403, server.handleRemoteKey(server.nonce, server.shortCode, clientIp, "HOME").first)
            assertEquals(403, server.handleRemoteKey(server.nonce, server.shortCode, "192.168.1.99", "HOME").first)
            // 同 IP 去重，但不同设备各自生成一条授权请求；不同设备互不借用授权
            assertEquals(2, server.pending.count { it.kind == PairingPayloadKind.REMOTE_AUTH })
            assertNotNull(server.takeRequest(authReq.id))
            server.approveClient(authReq.sourceAddress)
            assertEquals(403, server.handleRemoteKey(server.nonce, server.shortCode, "192.168.1.99", "HOME").first)

            // 推流播放：正常与非法协议拦截
            val (okPlay, _) = server.handleRemotePlay(server.nonce, server.shortCode, clientIp, "https://cdn.example/4k.m3u8", "测试4K")
            assertEquals(200, okPlay)
            assertEquals("https://cdn.example/4k.m3u8" to "测试4K", played)

            val (badProto, _) = server.handleRemotePlay(server.nonce, server.shortCode, clientIp, "javascript:alert(1)", "bad")
            assertEquals(400, badProto)

            // 远程搜片：正常与空词拦截
            val (okSearch, _) = server.handleRemoteSearch(server.nonce, server.shortCode, clientIp, "流浪地球2")
            assertEquals(200, okSearch)
            assertEquals("流浪地球2", searched)

            val (emptySearch, _) = server.handleRemoteSearch(server.nonce, server.shortCode, clientIp, "   ")
            assertEquals(400, emptySearch)

            // 虚拟遥控：正常、非法按键与错误短码
            val (okKey, _) = server.handleRemoteKey(server.nonce, server.shortCode, clientIp, "play_pause")
            assertEquals(200, okKey)
            assertEquals("PLAY_PAUSE", keySent)

            val (badKey, _) = server.handleRemoteKey(server.nonce, server.shortCode, clientIp, "REBOOT_BOX")
            assertEquals(400, badKey)

            val (badCode, _) = server.handleRemoteKey(server.nonce, "000000", clientIp, "OK")
            assertEquals(429, badCode)
        } finally {
            server.stop()
        }
    }

    @Test
    fun dlnaReceiverMatchesSsdpAndParsesSoapAndTime() {
        assertTrue(DlnaReceiver.matchesSsdpSearchTarget("ssdp:all"))
        assertTrue(DlnaReceiver.matchesSsdpSearchTarget("upnp:rootdevice"))
        assertTrue(DlnaReceiver.matchesSsdpSearchTarget(DlnaReceiver.MEDIA_RENDERER_TYPE))
        assertTrue(DlnaReceiver.matchesSsdpSearchTarget(DlnaReceiver.AV_TRANSPORT_TYPE))
        assertFalse(DlnaReceiver.matchesSsdpSearchTarget("urn:schemas-upnp-org:device:InternetGatewayDevice:1"))

        val ssdp = DlnaReceiver.buildSsdpSearchResponse(
            location = "http://192.168.1.10:49152/description.xml",
            st = DlnaReceiver.MEDIA_RENDERER_TYPE,
            usn = "uuid:test::${DlnaReceiver.MEDIA_RENDERER_TYPE}",
        )
        assertTrue(ssdp.contains("HTTP/1.1 200 OK"))
        assertTrue(ssdp.contains("LOCATION: http://192.168.1.10:49152/description.xml"))

        val soap = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                  <InstanceID>0</InstanceID>
                  <CurrentURI>https://stream.example/movie.m3u8?a=1&amp;b=2</CurrentURI>
                  <CurrentURIMetaData>&lt;DIDL-Lite&gt;&lt;item&gt;&lt;dc:title&gt;沙丘2 4K&lt;/dc:title&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</CurrentURIMetaData>
                </u:SetAVTransportURI>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        val target = DlnaReceiver.parseDlnaSetUriSoap(soap)
        assertNotNull(target)
        assertEquals("https://stream.example/movie.m3u8?a=1&b=2", target!!.uri)
        assertEquals("沙丘2 4K", target.title)

        assertNull(DlnaReceiver.parseDlnaSetUriSoap("<CurrentURI>file:///etc/passwd</CurrentURI>"))

        assertEquals(3_723_000L, DlnaReceiver.parseDlnaTimeToMs("01:02:03"))
        assertEquals(5_000L, DlnaReceiver.parseDlnaTimeToMs("00:00:05.500"))
        assertEquals(-1L, DlnaReceiver.parseDlnaTimeToMs("bad-time"))
        assertEquals("01:02:03", DlnaReceiver.formatDlnaTime(3_723_000L))
    }

    @Test
    fun remoteAssistantSupportsCodeFreePersistentSessionAndHomeKey() {
        val server = PairingServer()
        var lastKey = ""
        server.onRemoteKey = { lastKey = it }
        try {
            val port = server.start(ttlMs = 0L, preferredPort = 0)
            assertTrue(port > 0)
            assertTrue(server.isRunning())
            assertEquals(Long.MAX_VALUE, server.remainingMs())

            // 首次遥控请求被 403 拦截并生成授权请求；电视端允许后，免配对码（空 code）即可遥控、搜片、推流与推送链接
            val clientIp = "192.168.1.88"
            val (denied, _) = server.handleRemoteKey(server.nonce, "", clientIp, "home")
            assertEquals(403, denied)
            val authReq = server.pending.single { it.kind == PairingPayloadKind.REMOTE_AUTH }
            assertNotNull(server.takeRequest(authReq.id))
            server.approveClient(authReq.sourceAddress)

            val (kStatus, _) = server.handleRemoteKey(server.nonce, "", clientIp, "home")
            assertEquals(200, kStatus)
            assertEquals("HOME", lastKey)

            val (sStatus, _) = server.handleRemoteSearch(server.nonce, "", clientIp, "沙丘2")
            assertEquals(200, sStatus)

            val (pStatus, _) = server.handleRemotePlay(server.nonce, "", clientIp, "https://cdn.example/demo.m3u8", "沙丘2")
            assertEquals(200, pStatus)

            val (uStatus, _) = server.submitPayload(server.nonce, "", "url", "https://example.com/live.m3u", clientIp)
            assertEquals(200, uStatus)

            // 服务重启（会话重置）后设备授权清空，需重新在电视上确认
            server.stop()
            server.start(ttlMs = 0L, preferredPort = 0)
            assertEquals(403, server.handleRemoteKey(server.nonce, "", clientIp, "home").first)
        } finally {
            server.stop()
        }
    }

    @Test
    fun liveParserAndFallbackSupportHeadersGbkDowngradeRedirectAndEightRoutes() {
        // 1. GBK 编码 TXT 自动解码
        val gbkBytes = "央视频道,#genre#\nCCTV1,http://a.example/1.m3u8\$电信\n".toByteArray(java.nio.charset.Charset.forName("GBK"))
        val decoded = LiveCatalogCache.decodeLivePlaylistBytes(gbkBytes)
        assertTrue(decoded.contains("央视频道"))
        assertTrue(decoded.contains("电信"))

        // 2. #EXTVLCOPT + #KODIPROP + 内联 |Header + $线路名 + 归一化 tvg-id
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="CCTV-1" group-title="央视",CCTV1
            #EXTVLCOPT:http-user-agent=AptvPlayer/1.4
            #EXTVLCOPT:http-referrer=https://live.example/
            http://edge1.example/cctv1.m3u8|Origin=https://live.example${'$'}电信4K
            #EXTINF:-1 tvg-id="cctv1" group-title="央视",CCTV1
            http://edge2.example/cctv1.flv${'$'}联通备用
        """.trimIndent()
        val channels = CatalogParser.live(m3u, "live-src", "https://hub.example/list.m3u")
        assertEquals(1, channels.size)
        val ch = channels.first()
        assertFalse(ch.liveIdentityConflict)
        assertEquals(2, ch.lines.size)
        assertTrue(ch.lines[0].name.contains("电信4K"))
        assertTrue(ch.lines[1].name.contains("联通备用"))
        val savedHeaders = LiveCatchupAndProtocol.entryHeadersFor("http://edge1.example/cctv1.m3u8")
        assertEquals("AptvPlayer/1.4", savedHeaders["User-Agent"])
        assertEquals("https://live.example/", savedHeaders["Referer"])
        assertEquals("https://live.example", savedHeaders["Origin"])

        // 3. 直播允许 HTTPS -> HTTP 302 降级重定向，同时剥离敏感头
        val hop = SourceHttpRedirects.follow(
            current = "https://short.example/cctv1",
            location = "http://isp.example:8080/live/cctv1.m3u8",
            status = 302,
            headers = mapOf("User-Agent" to "okhttp/4.12.0", "Authorization" to "Bearer secret", "Referer" to "https://short.example/"),
            allowHttpsDowngrade = true,
        )
        assertEquals("http://isp.example:8080/live/cctv1.m3u8", hop.url)
        assertFalse("Authorization" in hop.headers)
        assertEquals("okhttp/4.12.0", hop.headers["User-Agent"])

        // 4. 运行期多路线自动换线支持最多 8 条且纳入 rtmp/rtsp/rtp
        val multiLines = (1..6).map { i -> PlayLine("线路 $i", listOf(Episode("CCTV1", "http://s$i.example/live.m3u8"))) } +
            listOf(
                PlayLine("线路 7", listOf(Episode("CCTV1", "rtsp://192.168.1.2:554/ch1"))),
                PlayLine("线路 8", listOf(Episode("CCTV1", "rtp://239.1.1.1:5000"))),
            )
        val multiCh = Media(id = "ch1", sourceId = "live-src", remoteId = "ch1", title = "CCTV1", domain = "live", lines = multiLines)
        val attempted4 = multiLines.take(4).map { it.episodes.first().url }.toSet()
        val remaining = liveRuntimeFallbackCandidates(multiCh, attempted4)
        assertEquals(4, remaining.size)
        assertTrue(remaining.any { it.second.url.startsWith("rtsp://") })
        assertTrue(remaining.any { it.second.url.startsWith("rtp://") })

        // 5. IPv6 方括号字面量修复
        assertTrue(NetworkRuleParser.isLiteralIp("[2409:8a00:1234::1]"))
        assertTrue(NetworkRuleParser.isLiteralIp("2409:8a00:1234::1"))
        assertFalse(NetworkRuleParser.isLiteralIp("live.example.com"))
    }

    @Test
    fun pairingServerHandlesKeepAliveBurstKeysWithoutIdleSocketBlocking() {
        val server = PairingServer()
        val received = java.util.Collections.synchronizedList(mutableListOf<String>())
        server.onRemoteKey = { key -> received += key }
        val idleSockets = List(4) { java.net.Socket() }
        val burstSocket = java.net.Socket()
        try {
            val port = server.start(ttlMs = 0L, preferredPort = 0)
            assertTrue(port > 0)

            // 授权本机回环地址（127.0.0.1），随后突发按键走真实 HTTP 通道
            assertEquals(403, server.handleRemoteKey(server.nonce, "", "127.0.0.1", "OK").first)
            val authReq = server.pending.single { it.kind == PairingPayloadKind.REMOTE_AUTH }
            assertNotNull(server.takeRequest(authReq.id))
            server.approveClient(authReq.sourceAddress)

            // 模拟手机浏览器同时开启 4 条空闲预连接（连上后不发送任何字节），绝不可阻塞按键通道！
            idleSockets.forEach { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 1000) }

            // 另一条 HTTP/1.1 Keep-Alive 长连接在同连接上快速连发 12 次方向键
            burstSocket.connect(java.net.InetSocketAddress("127.0.0.1", port), 1000)
            burstSocket.soTimeout = 2000
            burstSocket.tcpNoDelay = true
            val out = burstSocket.getOutputStream()
            val inp = java.io.BufferedInputStream(burstSocket.getInputStream())

            fun readHttpResp(): Pair<String, String> {
                fun readLine(): String {
                    val sb = StringBuilder()
                    while (true) {
                        val b = inp.read()
                        if (b < 0) break
                        if (b == 10) return sb.toString().removeSuffix("\r")
                        sb.append(b.toChar())
                    }
                    return sb.toString()
                }
                val statusLine = readLine()
                var contentLen = 0
                while (true) {
                    val h = readLine()
                    if (h.isEmpty()) break
                    if (h.lowercase().startsWith("content-length:")) {
                        contentLen = h.substringAfter(':').trim().toIntOrNull() ?: 0
                    }
                }
                val bodyBytes = ByteArray(contentLen)
                var read = 0
                while (read < contentLen) {
                    val c = inp.read(bodyBytes, read, contentLen - read)
                    if (c <= 0) break
                    read += c
                }
                return statusLine to bodyBytes.toString(Charsets.UTF_8)
            }

            // 1. 先 GET / 检查页面包含零延迟触控与有序连发队列，且返回 keep-alive
            val pageReq = "GET / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: keep-alive\r\n\r\n"
            out.write(pageReq.toByteArray(Charsets.UTF_8))
            out.flush()
            val (pageStatus, pageBody) = readHttpResp()
            assertTrue(pageStatus.contains("200"))
            assertTrue(pageBody.contains("touch-action:manipulation"))
            assertTrue(pageBody.contains("enqueueKey"))
            assertTrue(pageBody.contains("pointerdown"))

            // 2. 在同一条 Keep-Alive 连接上连续突发发送 12 个方向键
            val expectedKeys = listOf("RIGHT", "RIGHT", "RIGHT", "DOWN", "DOWN", "LEFT", "LEFT", "UP", "UP", "RIGHT", "DOWN", "OK")
            val startNs = System.nanoTime()
            for (k in expectedKeys) {
                val payload = """{"session":"${server.nonce}","key":"$k"}"""
                val payloadBytes = payload.toByteArray(Charsets.UTF_8)
                val req = "POST /remote-key HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nOrigin: http://127.0.0.1:$port\r\nContent-Type: application/json\r\nContent-Length: ${payloadBytes.size}\r\nConnection: keep-alive\r\n\r\n"
                out.write(req.toByteArray(Charsets.UTF_8))
                out.write(payloadBytes)
                out.flush()
                val (st, body) = readHttpResp()
                assertTrue("Expected 200 for $k but got $st", st.contains("200"))
                assertTrue(body.contains("\"ok\":true"))
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertEquals(expectedKeys, received.toList())
            assertTrue("12 burst keys should complete rapidly without idle-socket blocking, took ${elapsedMs}ms", elapsedMs < 1500L)
        } finally {
            idleSockets.forEach { runCatching { it.close() } }
            runCatching { burstSocket.close() }
            server.stop()
        }
    }

    @Test
    fun searchHitSourceOrderingPreservesExistingOrderDuringStreaming() {
        val s1 = SearchSourceStatus(sourceId = "src-normal", name = "普通秒播", state = "done", count = 5)
        val s2 = SearchSourceStatus(sourceId = "src-4k", name = "玩偶4K原画", state = "done", count = 2)
        val s3 = SearchSourceStatus(sourceId = "src-more", name = "木偶网盘", state = "done", count = 20)

        // 首批排序：4K 优先，再按命中数降序
        val firstBatch = SearchEnhancements.orderSearchHitSources(
            statuses = listOf(s1, s2),
            countsBySource = mapOf("src-normal" to 5, "src-4k" to 2),
            previousOrder = emptyList(),
            preserveExistingOrder = false,
        )
        assertEquals(listOf("src-4k", "src-normal"), firstBatch.map { it.sourceId })

        // 流式增量回包：已有源数量变化或新增大数量源时，不破坏既有子源顺序，新源顺序追加
        val secondBatch = SearchEnhancements.orderSearchHitSources(
            statuses = listOf(s1, s2, s3),
            countsBySource = mapOf("src-normal" to 30, "src-4k" to 2, "src-more" to 20),
            previousOrder = firstBatch.map { it.sourceId },
            preserveExistingOrder = true,
        )
        assertEquals(listOf("src-4k", "src-normal", "src-more"), secondBatch.map { it.sourceId })
    }

    @Test
    fun catalogSummaryDecodesHtmlEntitiesAndNormalizesWhitespace() {
        val raw = "<p>&nbsp;&nbsp;第一段&amp;nbsp;故事&ldquo;开始&rdquo;&mdash;&#39;测试&#39;</p><p>第二段&#160;&#xA0;&lt;高清&gt;&amp;原盘&hellip;</p>"
        val cleaned = CatalogParser.summaryText(raw)
        assertEquals("第一段 故事“开始”—'测试'\n第二段 <高清>&原盘…", cleaned)
        assertFalse(cleaned.contains("&nbsp;"))
        assertFalse(cleaned.contains("<p>"))

        // 转义 HTML 标签（如 &lt;p&gt; / &lt;br/&gt;）应一并剥离，合法 <高清> 保留
        assertEquals("段落一\n段落二 <4K>", CatalogParser.summaryText("&lt;p&gt;段落一&lt;br/&gt;段落二 &lt;4K&gt;&lt;/p&gt;"))

        // 仅含实体不含标签时同样解码，纯净文本走快路径无损保留
        assertEquals("主演：张三 李四", CatalogParser.summaryText("主演：张三&nbsp;&nbsp;李四"))
        assertEquals("普通中文简介保持原样", CatalogParser.summaryText("普通中文简介保持原样"))
        assertEquals("非法实体保留&#99999999;不崩溃", CatalogParser.summaryText("非法实体保留&#99999999;不崩溃"))
    }

    @Test
    fun expandedRailPaletteEnforcesHighOpacityAcrossGlassThemes() {
        val obsidian = TvThemeId.OBSIDIAN_AMBER.expandedRailOpacity()
        val liquid = TvThemeId.LIQUID_GLASS.expandedRailOpacity()
        assertTrue(obsidian.minAlpha >= 0.98f)
        assertTrue(liquid.minAlpha >= 0.99f)
        assertTrue(obsidian.scrimAlpha >= 0.54f)
        assertTrue(liquid.scrimAlpha >= 0.38f)
        assertEquals(1.0f, TvThemeId.SPRING.expandedRailOpacity().minAlpha, 0.001f)
    }
}
