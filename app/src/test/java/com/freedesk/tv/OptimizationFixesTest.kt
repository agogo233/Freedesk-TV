package com.freedesk.tv

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CompletableFuture

class OptimizationFixesTest {
    @Test fun selectLanAddressSkipsVpnAndPrefersPhysicalLan() {
        val selected = selectLanAddress(listOf(
            NetworkCandidate("lo", "127.0.0.1", isUp = true, isLoopback = true),
            NetworkCandidate("tun0", "172.19.0.1", isUp = true, isPointToPoint = true),
            NetworkCandidate("FlClash", "198.18.0.1", isUp = true, isPointToPoint = true),
            NetworkCandidate("docker0", "172.17.0.1", isUp = true),
            NetworkCandidate("wlan0", "192.168.1.88", isUp = false),
            NetworkCandidate("eth0", "192.168.1.99", isUp = true),
        ))
        assertEquals("192.168.1.99", selected)
    }

    @Test fun selectLanAddressFallsBackCleanlyWhenOnlyOtherOrVirtualInterfacesExist() {
        assertEquals("10.0.0.5", selectLanAddress(listOf(
            NetworkCandidate("tun0", "172.19.0.1", isPointToPoint = true),
            NetworkCandidate("br0", "10.0.0.5"),
        )))
        assertEquals("172.19.0.1", selectLanAddress(listOf(
            NetworkCandidate("tun0", "172.19.0.1", isPointToPoint = true),
        )))
        assertEquals("", selectLanAddress(listOf(
            NetworkCandidate("wlan0", "192.168.1.10", isUp = false),
        )))
    }

    @Test fun stagedLocalImportFileNameUsesSha256AndMatchesContentFormat() {
        val jsonName = stagedLocalImportFileName("content://docs/1", "\uFEFF  // comment\n{\"sites\":[]}")
        assertTrue(jsonName.endsWith(".json"))
        assertEquals(64 + ".json".length, jsonName.length)

        val m3uName = stagedLocalImportFileName("content://docs/2", "#EXTM3U\n#EXTINF:-1,CCTV1\nhttp://example.org/1.m3u8")
        assertTrue(m3uName.endsWith(".m3u"))

        val txtName = stagedLocalImportFileName("content://docs/3", "央视,#genre#\nCCTV1,http://example.org/1.m3u8")
        assertTrue(txtName.endsWith(".txt"))

        // "Aa" 与 "BB" 的 32 位 String.hashCode() 相同，SHA-256 不应碰撞。
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertNotEquals(
            stagedLocalImportFileName("Aa", "#EXTM3U"),
            stagedLocalImportFileName("BB", "#EXTM3U"),
        )
    }

    @Test fun keyedSaveQueueAllowsDistinctKeysWhileDebouncingSameKey() {
        val subtitleFuture = CompletableFuture<Void>()
        val seekFuture = CompletableFuture<Void>()
        val committed = mutableListOf<String>()
        val queue = KeyedSaveQueue(CoroutineScope(Dispatchers.Unconfined))

        assertTrue(queue.submit("subtitleSize") { committed += "subtitleSize=32"; subtitleFuture })
        assertEquals("正在保存播放设置…", queue.status)

        // 同一 Key 保存中应防重忽略；不同 Key 应正常入队不丢失。
        assertFalse(queue.submit("subtitleSize") { committed += "subtitleSize=24"; CompletableFuture.completedFuture(null) })
        assertTrue(queue.submit("seekStep") { committed += "seekStep=30"; seekFuture })
        assertEquals(listOf("subtitleSize=32", "seekStep=30"), committed)

        subtitleFuture.complete(null)
        assertEquals("正在保存播放设置…", queue.status)

        seekFuture.complete(null)
        assertEquals("", queue.status)
    }

    @Test fun keyedSaveQueueReportsFailureAndAllowsRetry() {
        val first = CompletableFuture<Void>()
        val second = CompletableFuture<Void>()
        var calls = 0
        val queue = KeyedSaveQueue(CoroutineScope(Dispatchers.Unconfined))

        assertTrue(queue.submit("autoNext") { calls++; first })
        first.completeExceptionally(IOException("播放设置保存失败，请重试"))
        assertEquals("播放设置保存失败，请重试", queue.status)

        assertTrue(queue.submit("autoNext") { calls++; second })
        assertEquals("正在保存播放设置…", queue.status)
        second.complete(null)
        assertEquals("", queue.status)
        assertEquals(2, calls)
    }

    @Test fun proxyWatchdogKeepsPausedClientAliveWhileLeaseActiveAndEscalatesOnlyOnHardStall() {
        // 播放器暂停 120 秒但租约仍活跃：必须刷新进度，不能断流或杀进程。
        assertEquals(
            ProxyWatchdogAction.REFRESH_PROGRESS,
            decideProxyWatchdogAction(
                nowMs = 150_000L,
                lastProgressMs = 30_000L,
                inClientWrite = true,
                hasBoundLease = true,
                leaseAlive = true,
                abortTriggeredAtMs = 0L,
            ),
        )
        // 租约过期后（不再续租）：优雅中止单连接，不直接杀进程。
        assertEquals(
            ProxyWatchdogAction.ABORT_CONNECTION,
            decideProxyWatchdogAction(
                nowMs = 35_000L,
                lastProgressMs = 30_000L,
                inClientWrite = true,
                hasBoundLease = true,
                leaseAlive = false,
                abortTriggeredAtMs = 0L,
            ),
        )
        // 上游读卡住超 30 秒：先优雅中止连接。
        assertEquals(
            ProxyWatchdogAction.ABORT_CONNECTION,
            decideProxyWatchdogAction(
                nowMs = 60_000L,
                lastProgressMs = 30_000L,
                inClientWrite = false,
                hasBoundLease = true,
                leaseAlive = true,
                abortTriggeredAtMs = 0L,
            ),
        )
        // 中止已触发但尚在宽限期内：等待连接退出。
        assertEquals(
            ProxyWatchdogAction.WAIT,
            decideProxyWatchdogAction(
                nowMs = 65_000L,
                lastProgressMs = 30_000L,
                inClientWrite = false,
                hasBoundLease = true,
                leaseAlive = true,
                abortTriggeredAtMs = 60_000L,
            ),
        )
        // 优雅中止超过宽限期仍无法退出（插件死锁）：兜底强杀进程。
        assertEquals(
            ProxyWatchdogAction.KILL_PROCESS,
            decideProxyWatchdogAction(
                nowMs = 70_000L,
                lastProgressMs = 30_000L,
                inClientWrite = false,
                hasBoundLease = true,
                leaseAlive = true,
                abortTriggeredAtMs = 60_000L,
            ),
        )
    }

    @Test fun catalogBatchInitialTargetLimitsFirstScreenBurst() {
        assertEquals(20, CatalogBatch.initialTarget(5))
        assertEquals(16, CatalogBatch.initialTarget(4))
        assertTrue(CatalogBatch.initialTarget(5) < CatalogBatch.target(5))
    }

    @Test fun vodCatalogDiskCacheRoundTripsStaticSourcesAndExcludesDynamicSources() {
        val dir = java.nio.file.Files.createTempDirectory("freedesk-vod-swr-test").toFile()
        try {
            val cache = VodCatalogDiskCache(dir, ttlMs = 60_000L)
            val cms = Source("cms-1", "CMS源", "https://example.org/api.php", 1, origin = "repo")
            val dynamic = cms.copy(id = "dyn-1", kind = 3)
            val page = CatalogPage(
                categories = listOf(Category("1", "电影")),
                media = listOf(Media("m1", cms.id, "101", "示例电影", poster = "https://example.org/1.jpg")),
                page = 1,
                pageCount = 5,
                categoriesProvided = true,
            )
            cache.write(cms, "", page)
            val restored = cache.read(cms, "")
            assertEquals(1, restored?.media?.size)
            assertEquals("示例电影", restored?.media?.single()?.title)
            assertEquals("电影", restored?.categories?.single()?.name)

            cache.write(dynamic, "", page)
            assertEquals(null, cache.read(dynamic, ""))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun pairingQrMatrixEncodesLanUrlWithExpectedBounds() {
        val matrix = encodePairingQrMatrix("http://192.168.1.100:54321")
        assertTrue(matrix != null && matrix.size >= 21)
        assertTrue(matrix!!.modules.any { it } && matrix.modules.any { !it })
        assertEquals(null, encodePairingQrMatrix("   "))
    }

    @Test fun pairingServerAcceptsUrlPushAndFileUploadAndRejectsInvalidPayloads() {
        val server = PairingServer()
        try {
            server.start()
            // 1. 合法 URL 推送成功入队为 PairingPayloadKind.URL
            val okUrl = server.submitPayload(
                session = server.nonce,
                code = server.shortCode,
                mode = "url",
                rawConfig = "https://example.org/tv.json",
                sourceAddress = "192.168.1.20",
            )
            assertEquals(200, okUrl.first)
            val urlReq = server.pending.single()
            assertEquals(PairingPayloadKind.URL, urlReq.kind)
            assertEquals("https://example.org/tv.json", urlReq.config)
            assertEquals("192.168.1.20", urlReq.sourceAddress)
            assertTrue(server.takeRequest(urlReq.id) != null)

            // 2. 含内嵌账号密码的 URL 被拒绝
            val badUrl = server.submitPayload(
                session = server.nonce,
                code = server.shortCode,
                mode = "url",
                rawConfig = "https://user:pass@example.org/tv.json",
                sourceAddress = "192.168.1.20",
            )
            assertEquals(400, badUrl.first)

            // 3. 合法 M3U 直播文件上传成功入队为 PairingPayloadKind.FILE 且清洗路径名
            val okFile = server.uploadPayload(
                session = server.nonce,
                code = server.shortCode,
                rawFileName = "../download/my-live.m3u",
                content = "#EXTM3U\n#EXTINF:-1,测试台\nhttps://example.org/live.m3u8\n",
                sourceAddress = "192.168.1.20",
            )
            assertEquals(200, okFile.first)
            val fileReq = server.pending.single()
            assertEquals(PairingPayloadKind.FILE, fileReq.kind)
            assertEquals("my-live.m3u", fileReq.fileName)
            assertTrue(server.takeRequest(fileReq.id) != null)

            // 4. 不可识别的非配置文本上传被拒绝
            val badFile = server.uploadPayload(
                session = server.nonce,
                code = server.shortCode,
                rawFileName = "notes.txt",
                content = "just some random plain text without urls",
                sourceAddress = "192.168.1.20",
            )
            assertEquals(400, badFile.first)
        } finally {
            server.stop()
        }
    }

    @Test fun compactHorizontalInsetKeepsQuarterMarginWithMinimumFocusBuffer() {
        val tv = TvDisplaySettings(television = true, layoutWidth = 1280f, layoutHeight = 720f, safeInset = 0)
        val insets = tv.controlInsets()
        assertEquals(64f, insets.horizontal, 0.01f)
        assertEquals(16f, tvCompactHorizontalInset(insets), 0.01f)
        val narrow = TvDisplaySettings(television = false, layoutWidth = 960f, layoutHeight = 540f, safeInset = 0).controlInsets()
        assertEquals(8f, tvCompactHorizontalInset(narrow), 0.01f)
    }

    @Test fun runtimePackageExtractsImagePrefixedZipAndAllowsRemoteMd5Hint() {
        val fakePngPrefix = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x01, 0x02)
        val fakeZip = byteArrayOf(0x50, 0x4b, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        val combined = fakePngPrefix + fakeZip
        val stripped = RuntimePackage.extractArchivePayload(combined)
        assertTrue(stripped.contentEquals(fakeZip))

        val source = Source(
            id = "remote-md5-src",
            name = "远端MD5测试源",
            url = "csp_Sample",
            kind = 3,
            spider = "https://example.org/spider.jar;md5;https://example.org/spider.md5",
        )
        val ref = RuntimeReference.from(source)
        assertEquals("https://example.org/spider.jar", ref.url)
        assertEquals("", ref.md5)
    }

    @Test fun genericProtectedAndNativeDexBecomeExecutableWhileUnpackagedNativeStaysBlocked() {
        val guardInspection = RuntimeInspection(
            sha256 = "1688386d2e21a75f3f086b3680df7cbd7e838714804f3182b8bfd64e9fbb4531",
            bytes = 1_200_000,
            md5Checked = false,
            dexCount = 1,
            classCount = 120,
            siteClassFound = true,
            nativeAbis = listOf("arm64-v8a", "armeabi-v7a"),
            protectedPayload = true,
            codeLoading = true,
            processExecution = true,
            nativeLibraries = listOf(
                NativeLibraryInfo("assets/wexguard_v7.so", "armeabi-v7a", "a".repeat(64), 2, false, needed = listOf("libc.so", "libdl.so")),
            ),
            protectedPayloads = listOf(ProtectedPayloadInfo("assets/wexshinidie.guard", 962 * 1024, "b".repeat(64))),
            nativeLoading = true,
            hasInitClass = true,
        )
        assertFalse(guardInspection.protectedDexExecutable)
        assertTrue(guardInspection.genericProtectedDexExecutable)
        assertTrue(guardInspection.executable)
        assertEquals("通用保护壳 DEX", guardInspection.tierLabel)

        val genericNative = guardInspection.copy(
            protectedPayload = false,
            protectedPayloads = emptyList(),
        )
        assertTrue(genericNative.genericNativeDexExecutable)
        assertTrue(genericNative.executable)

        // 包内没有打包原生库但声明原生加载：仍必须保持不可直接执行。
        val unpackaged = genericNative.copy(nativeAbis = emptyList(), nativeLibraries = emptyList())
        assertTrue(unpackaged.unpackagedNativeLoading)
        assertFalse(unpackaged.executable)
    }

    @Test fun extractLocalConfigUrlDetectsLanConfigCenterAndIgnoresPublicUrls() {
        assertEquals(
            "http://192.168.1.100:19988/config",
            extractLocalConfigUrl("如果弹窗没有显示，请打开网页版配置中心: http://192.168.1.100:19988/config"),
        )
        assertEquals(
            "http://127.0.0.1:38925/proxy?do=pan&action=config",
            extractLocalConfigUrl("地址：http://127.0.0.1:38925/proxy?do=pan&action=config"),
        )
        assertEquals(null, extractLocalConfigUrl("官方网站 https://example.org/movie/123"))
        com.github.catvod.Proxy.set(38925)
        com.github.catvod.Proxy.setLanHost("192.168.1.100")
        assertEquals("http://127.0.0.1:38925/proxy", com.github.catvod.Proxy.getUrl(true))
        assertEquals("http://192.168.1.100:38925/proxy", com.github.catvod.Proxy.getUrl(false))
        com.github.catvod.Proxy.set(0)
        com.github.catvod.Proxy.setLanHost("")
    }

    @Test fun posterUrlPolicyParsesHeadersNormalizesProtocolAndMapsDefaultReferer() {
        val withHeaders = CatalogParser.posterUrl(
            "https://img9.doubanio.com/view/photo/s_ratio_poster/public/p123.jpg@Referer=https://movie.douban.com/@User-Agent=CustomUA/1.0",
            "csp_AiNewHuaJuanGuard",
        )
        val spec = PosterUrlPolicy.parse(withHeaders)
        assertEquals("https://img9.doubanio.com/view/photo/s_ratio_poster/public/p123.jpg", spec.url)
        assertEquals("https://movie.douban.com/", spec.headers["Referer"])
        assertEquals("CustomUA/1.0", spec.headers["User-Agent"])

        // 协议相对路径 + 含空格中文路径在动态源 csp_* 下也能保留有效 URL
        assertEquals("https://img.example.org/p.jpg", CatalogParser.posterUrl("//img.example.org/p.jpg", "csp_Test"))
        val chineseUrl = CatalogParser.posterUrl("https://img.example.org/误杀 3.jpg", "csp_Test")
        assertTrue(chineseUrl.startsWith("https://img.example.org/"))
        assertEquals("https://movie.douban.com/", PosterUrlPolicy.defaultRefererForHost("img1.doubanio.com"))
        assertEquals("https://www.bilibili.com/", PosterUrlPolicy.defaultRefererForHost("i0.hdslb.com"))
        assertEquals(null, PosterUrlPolicy.defaultRefererForHost("cdn.example.org"))
    }

    @Test fun runtimeCatalogSessionCacheSeparatesApprovalsAndHonorsTtl() {
        var now = 1_000L
        val cache = RuntimeCatalogSessionCache(clock = { now }, ttlMs = 60_000L)
        val baseSource = Source(
            id = "dyn-4k",
            name = "花卷4K",
            url = "csp_AiNewHuaJuanGuard",
            kind = 3,
            enabled = true,
            spider = "https://example.org/wex.jar",
        )
        val approved = baseSource.copy(
            runtimeSha256 = "a".repeat(64),
            runtimeConfigDigest = baseSource.configDigest,
            runtimeApprovedAt = 500L,
        )
        val page = CatalogPage(
            categories = listOf(Category("1", "臻彩严选")),
            media = listOf(Media("m1", approved.id, "1", "误杀3")),
            page = 1,
            pageCount = 10,
            categoriesProvided = true,
        )
        cache.put(approved, "1", 1, emptyMap(), page)
        assertEquals(1, cache.get(approved, "1", 1)?.media?.size)
        // 未批准或运行包摘要变化时绝不命中旧缓存
        assertEquals(null, cache.get(approved.copy(runtimeApprovedAt = 0L), "1", 1))
        assertEquals(null, cache.get(approved.copy(runtimeSha256 = "b".repeat(64)), "1", 1))
        // 超过 TTL 自动失效
        now += 61_000L
        assertEquals(null, cache.get(approved, "1", 1))
    }

    @Test fun orderParserCandidatesPrioritizesHealthyFlagMatchedAndCoolsDownFailedParsers() {
        val defs = playbackParserDefinitions(
            """{"parses":[
                {"name":"王","type":1,"url":"https://a.example/?url=","ext":{"flag":["qq"]}},
                {"name":"二","type":1,"url":"https://b.example/?url=","ext":{"flag":["iqiyi"]}},
                {"name":"小","type":1,"url":"https://c.example/?url=","ext":{"flag":["youku"]}},
                {"name":"网页","type":0,"url":"https://web.example/?url="}
            ]}""",
            "https://root.example/",
        )
        // 默认首选「王」，但「王」已冷却、上次成功是「小」、当前线路为 iqiyi：
        // 未冷却中「小」(上次成功) -> 「二」(flag 命中) -> 「王」(冷却兜底)；未开网页嗅探则排除「网页」
        val ordered = orderParserCandidates(
            definitions = defs,
            selectedName = "王",
            flag = "iqiyi",
            allowWeb = false,
            lastSuccessName = "小",
            cooledDownNames = setOf("王"),
        )
        assertEquals(listOf("小", "二", "王"), ordered.map { it.name })

        // 开启网页嗅探时，「网页」作为未冷却兜底加入且排在 JSON 之后
        val withWeb = orderParserCandidates(
            definitions = defs,
            selectedName = "王",
            flag = "qq",
            allowWeb = true,
            cooledDownNames = emptySet(),
        )
        assertEquals(listOf("王", "二", "小", "网页"), withWeb.map { it.name })
    }

    @Test fun extractDirectMediaFallbackRecoversDirectStreamAndSkipsHtmlPage() {
        val direct = extractDirectMediaFallback(
            """{"parse":1,"jx":1,"url":"https://cdn.example/video/index.m3u8?token=1"}""",
            "https://root.example/",
        )
        assertTrue(direct != null)
        assertEquals(0, direct!!.getInt("parse"))
        assertEquals(0, direct.getInt("jx"))
        assertEquals("https://cdn.example/video/index.m3u8?token=1", direct.getString("url"))

        val htmlPage = extractDirectMediaFallback(
            """{"parse":1,"jx":1,"url":"https://v.qq.com/x/cover/abc.html"}""",
            "https://root.example/",
        )
        assertEquals(null, htmlPage)
    }

    @Test fun vodFallbackLineCandidatesMatchesSameNameOrIndexAcrossLines() {
        val media = Media(
            id = "m-moana",
            sourceId = "s-shixiong",
            remoteId = "1001",
            title = "海洋奇缘：启航",
            lines = listOf(
                PlayLine("独家1", listOf(Episode("1080P", "url-bad"))),
                PlayLine("大师兄", listOf(Episode("1080P", "url-good-1"))),
                PlayLine("独家6", listOf(Episode("HD", "url-good-2"))),
            ),
        )
        val candidates = vodFallbackLineCandidates(media, "独家1", Episode("1080P", "url-bad"))
        assertEquals(listOf("大师兄" to "url-good-1", "独家6" to "url-good-2"), candidates.map { it.first to it.second.url })
    }

    @Test fun isoBlurayParserParsesUdf250MetadataPartitionAndStrips192ByteM2tsHeaders() {
        // 构造一个迷你但严格符合 ECMA-167 / UDF 2.50 规范的蓝光 ISO 镜像（含 Metadata Partition + /BDMV/STREAM/00001.m2ts）
        val sector = 2048
        val totalSectors = 300
        val iso = ByteArray(totalSectors * sector)
        fun putU16(off: Int, v: Int) { iso[off] = (v and 0xFF).toByte(); iso[off + 1] = ((v ushr 8) and 0xFF).toByte() }
        fun putU32(off: Int, v: Long) {
            for (i in 0..3) iso[off + i] = ((v ushr (i * 8)) and 0xFFL).toByte()
        }
        fun putU64(off: Int, v: Long) {
            for (i in 0..7) iso[off + i] = ((v ushr (i * 8)) and 0xFFL).toByte()
        }
        fun putLongAd(off: Int, len: Long, block: Long, partRef: Int) {
            putU32(off, len); putU32(off + 4, block); putU16(off + 8, partRef)
        }
        fun putFid(bufOff: Int, name: String, isDir: Boolean, block: Long, partRef: Int): Int {
            putU16(bufOff, 257)
            iso[bufOff + 18] = (if (isDir) 0x02 else 0x00).toByte()
            val nameBytes = name.toByteArray(Charsets.ISO_8859_1)
            iso[bufOff + 19] = (nameBytes.size + 1).toByte()
            putLongAd(bufOff + 20, sector.toLong(), block, partRef)
            putU16(bufOff + 36, 0)
            iso[bufOff + 38] = 8
            System.arraycopy(nameBytes, 0, iso, bufOff + 39, nameBytes.size)
            return ((38 + nameBytes.size + 1 + 3) / 4) * 4
        }

        // AVDP @ Sector 256 -> MVDS @ Sector 32 (4 sectors)
        val avdp = 256 * sector
        putU16(avdp, 2); putU32(avdp + 16, 4L * sector); putU32(avdp + 20, 32L)

        // MVDS[0] @ Sector 32: Partition Descriptor (Tag 5), partNum=0, startSector=64, length=200
        val pd = 32 * sector
        putU16(pd, 5); putU16(pd + 22, 0); putU32(pd + 188, 64L); putU32(pd + 192, 200L)

        // MVDS[1] @ Sector 33: LVD (Tag 6), blockSize=2048, FSD @ partRef=1 block=0, 2 Partition Maps (Physical 0 + Metadata 1 @ physBlock=0)
        val lvd = 33 * sector
        putU16(lvd, 6); putU32(lvd + 212, sector.toLong())
        putLongAd(lvd + 248, sector.toLong(), 0L, 1) // FSD in Metadata Partition ref=1, block=0
        putU32(lvd + 264, 70L); putU32(lvd + 268, 2L)
        // Map 0 (Physical, len=6) @ lvd+440
        iso[lvd + 440] = 1; iso[lvd + 441] = 6; putU16(lvd + 444, 0)
        // Map 1 (Metadata, len=64) @ lvd+446
        iso[lvd + 446] = 2; iso[lvd + 447] = 64
        "*UDF Metadata Partition".toByteArray(Charsets.ISO_8859_1).copyInto(iso, lvd + 450)
        putU16(lvd + 446 + 38, 0); putU32(lvd + 446 + 40, 0L); putU32(lvd + 446 + 44, 0L)

        // Metadata File Entry (Tag 266) @ physical sector 64 (part0 block 0) -> metadata data @ part0 blocks 1..16
        val metaFe = 64 * sector
        putU16(metaFe, 266); iso[metaFe + 27] = 250.toByte(); putU16(metaFe + 34, 0) // Short AD
        putU64(metaFe + 56, 16L * sector); putU32(metaFe + 208, 0L); putU32(metaFe + 212, 8L)
        putU32(metaFe + 216, 16L * sector); putU32(metaFe + 220, 1L)

        // Metadata Partition starts at physical sector 65:
        // metaBlock 0 (phys 65): FSD (Tag 256), rootDir ICB = (partRef=1, block=1)
        val fsd = 65 * sector
        putU16(fsd, 256); putLongAd(fsd + 400, sector.toLong(), 1L, 1)

        // metaBlock 1 (phys 66): Root Dir FE (Tag 266, inline FID "BDMV" -> block=2)
        val rootFe = 66 * sector
        putU16(rootFe, 266); iso[rootFe + 27] = 4; putU16(rootFe + 34, 3) // Inline
        val rootFidLen = putFid(rootFe + 216, "BDMV", true, 2L, 1)
        putU64(rootFe + 56, rootFidLen.toLong()); putU32(rootFe + 212, rootFidLen.toLong())

        // metaBlock 2 (phys 67): BDMV Dir FE (inline FID "STREAM" -> block=3)
        val bdmvFe = 67 * sector
        putU16(bdmvFe, 266); iso[bdmvFe + 27] = 4; putU16(bdmvFe + 34, 3)
        val bdmvFidLen = putFid(bdmvFe + 216, "STREAM", true, 3L, 1)
        putU64(bdmvFe + 56, bdmvFidLen.toLong()); putU32(bdmvFe + 212, bdmvFidLen.toLong())

        // metaBlock 3 (phys 68): STREAM Dir FE (inline FID "00001.m2ts" -> block=4)
        val streamFe = 68 * sector
        putU16(streamFe, 266); iso[streamFe + 27] = 4; putU16(streamFe + 34, 3)
        val streamFidLen = putFid(streamFe + 216, "00001.m2ts", false, 4L, 1)
        putU64(streamFe + 56, streamFidLen.toLong()); putU32(streamFe + 212, streamFidLen.toLong())

        // 构造 10 个 192B 蓝光 M2TS 包存放于物理分区 block 30 (phys sector 94)
        val packetCount = 10
        val m2tsBytes = packetCount * 192
        val m2tsPhysOff = (64 + 30) * sector
        for (p in 0 until packetCount) {
            val base = m2tsPhysOff + p * 192
            // 4B 蓝光到达时间戳头
            iso[base] = 0x11; iso[base + 1] = 0x22; iso[base + 2] = 0x33; iso[base + 3] = p.toByte()
            // 188B 标准 TS 载荷，首字节固定 0x47
            iso[base + 4] = 0x47
            for (b in 1 until 188) iso[base + 4 + b] = ((p * 13 + b) and 0xFF).toByte()
        }

        // metaBlock 4 (phys 69): 00001.m2ts FE (Tag 266, Long AD -> partRef=0, block=30)
        val m2tsFe = 69 * sector
        putU16(m2tsFe, 266); iso[m2tsFe + 27] = 5; putU16(m2tsFe + 34, 1) // Long AD
        putU64(m2tsFe + 56, m2tsBytes.toLong()); putU32(m2tsFe + 212, 16L)
        putLongAd(m2tsFe + 216, m2tsBytes.toLong(), 30L, 0)

        val reader = IsoRandomAccessReader { off, len ->
            val start = off.toInt().coerceIn(0, iso.size)
            val end = (start + len).coerceIn(start, iso.size)
            iso.copyOfRange(start, end)
        }
        val feature = IsoBlurayParser.parseMainFeature(reader, iso.size.toLong())
        assertTrue(feature != null)
        assertEquals("/BDMV/STREAM/00001.m2ts", feature!!.path)
        assertEquals(m2tsBytes.toLong(), feature.rawSize)
        assertTrue(feature.stripM2tsHeader)
        assertEquals((packetCount * 188).toLong(), feature.virtualLength)

        // 验证 192B -> 188B 剥离以及跨包随机 Seek（按 13 字节小块刻意切碎边界，零错位验证！）
        val seekStart = 188L * 3L + 50L
        val mapper = IsoVirtualStreamMapper(feature, seekStart, -1L)
        val rawSlice = iso.copyOfRange(m2tsPhysOff + mapper.toRawPosition(seekStart).toInt(), m2tsPhysOff + m2tsBytes)
        val decoded = ByteArray((feature.virtualLength - seekStart).toInt())
        var rawPos = 0; var outPos = 0
        while (outPos < decoded.size && rawPos < rawSlice.size) {
            val chunk = minOf(13, rawSlice.size - rawPos)
            val (w, c) = mapper.copyFromRawStream(rawSlice, rawPos, chunk, decoded, outPos, decoded.size - outPos)
            outPos += w; rawPos += c
        }
        assertEquals(decoded.size, outPos)
        // 验证第 4 包（相对 seekStart 偏移 188-50=138）首字节严格为 0x47
        assertEquals(0x47.toByte(), decoded[188 - 50])
        assertEquals(0x47.toByte(), decoded[188 - 50 + 188])

        // 验证方案 1：无历史时优先避开 .iso 选 .mkv
        val mixedMedia = Media(
            id = "m-iso", sourceId = "s", remoteId = "1", title = "空枪",
            lines = listOf(
                PlayLine("夸克原画", listOf(Episode("[24.2GB]4K.iso", "u1"), Episode("[21.9GB]4K.mkv", "u2"))),
            ),
        )
        assertEquals(0 to 1, resumeSelection(mixedMedia, null))
        assertTrue(IsoBlurayHint.looksLikeIso("[24.2GB]4KHQHDR10-GyWEB.iso【KONGQIANG2】"))
        assertFalse(IsoBlurayHint.looksLikeIso("[21.9GB]4K HDR 高码率.mkv"))
    }

    @Test fun runtimeCatalogSessionCacheRetainsCategoriesAndBrowseSnapshotAcrossTabs() {
        var now = 2_000L
        val cache = RuntimeCatalogSessionCache(clock = { now }, ttlMs = 180_000L)
        val base = Source(
            id = "dyn-huajuan",
            name = "花卷4K",
            url = "csp_AiNewHuaJuanGuard",
            kind = 3,
            enabled = true,
            spider = "https://example.org/wex.jar",
        )
        val approved = base.copy(
            runtimeSha256 = "c".repeat(64),
            runtimeConfigDigest = base.configDigest,
            runtimeApprovedAt = 1_000L,
        )
        val cats = listOf(Category("1", "臻彩严选"), Category("2", "电影"))
        val filters = mapOf("1" to listOf(CatalogFilter("year", "年份", listOf(CatalogFilterOption("2026", "2026")))))
        cache.putCategories(approved, cats, filters)
        val gotMeta = cache.getCategories(approved)
        assertEquals(2, gotMeta?.first?.size)
        assertEquals(1, gotMeta?.second?.get("1")?.size)
        // 批准摘要变更时分类缓存立即失效
        assertEquals(null, cache.getCategories(approved.copy(runtimeSha256 = "d".repeat(64))))

        val page = CatalogPage(cats, listOf(Media("m1", approved.id, "v1", "空枪")), 1, 5, sourceFilters = filters)
        val snapshot = CatalogBrowseSnapshot(
            source = approved,
            origins = setOf(approved.origin),
            category = "1",
            filters = emptyMap(),
            page = page,
            nextPage = 2,
            hasMore = true,
            route = "route-1",
            anchor = "m1",
            anchorIndex = 0,
            loadedAt = now,
        )
        cache.rememberBrowse(snapshot)
        assertEquals("m1", cache.browseSnapshot("route-1", setOf(approved.origin))?.anchor)
        assertEquals(null, cache.browseSnapshot("route-1", setOf("other-origin")))
        now += 181_000L
        assertEquals(null, cache.browseSnapshot("route-1", setOf(approved.origin)))
    }

    @Test fun vodDetailSessionCacheReturnsCachedDetailAndRejectsEmptyOrStaleEntries() {
        var now = 5_000L
        val cache = VodDetailSessionCache(clock = { now }, ttlMs = 120_000L)
        val base = Source(
            id = "dyn-4k",
            name = "花卷4K",
            url = "csp_AiNewHuaJuanGuard",
            kind = 3,
            enabled = true,
            spider = "https://example.org/wex.jar",
        )
        val approved = base.copy(
            runtimeSha256 = "e".repeat(64),
            runtimeConfigDigest = base.configDigest,
            runtimeApprovedAt = 2_000L,
        )
        val emptyMedia = Media("id1", approved.id, "r1", "空片", lines = emptyList())
        cache.put(approved, "r1", emptyMedia)
        assertEquals(null, cache.get(approved, "r1"))

        val richMedia = emptyMedia.copy(lines = listOf(PlayLine("夸克原画", listOf(Episode("4K.mkv", "u1")))))
        cache.put(approved, "r1", richMedia)
        assertEquals("夸克原画", cache.get(approved, "r1")?.lines?.firstOrNull()?.name)
        assertEquals(null, cache.get(approved.copy(runtimeSha256 = "f".repeat(64)), "r1"))
        now += 121_000L
        assertEquals(null, cache.get(approved, "r1"))
    }

    @Test fun adaptiveLayoutDensityMatchesAllDeviceFormFactorsAndProtectsContracts() {
        // 1. 电视盒子 1080p / 4K 与非 Leanback 投影仪（无触屏）均保持 1280x720 完整等效画布
        assertEquals(1.5f, adaptiveLayoutDensity(1920, 1080, 2f, compact = true, television = true, hasTouchscreen = false), 0.001f)
        assertEquals(3.0f, adaptiveLayoutDensity(3840, 2160, 4f, compact = true, television = true, hasTouchscreen = false), 0.001f)
        assertEquals(1.5f, adaptiveLayoutDensity(1920, 1080, 2f, compact = true, television = false, hasTouchscreen = false), 0.001f)
        assertEquals(1.5f, adaptiveLayoutDensity(1920, 1080, 3f, compact = true, television = false, hasTouchscreen = false), 0.001f)
        assertEquals(1.0f, adaptiveLayoutDensity(1280, 800, 1.5f, compact = true, television = false, hasTouchscreen = false), 0.001f)
        assertEquals(0.8f, adaptiveLayoutDensity(1024, 768, 1.0f, compact = true, television = false, hasTouchscreen = false), 0.001f)

        // 2. 平板（物理短边 >= 540dp）自动映射至 1280 基准宽度并完整保留纵横比
        assertEquals(2.0f, adaptiveLayoutDensity(2560, 1600, 2.0f, compact = true, television = false, hasTouchscreen = true), 0.001f)
        assertEquals(1.5625f, adaptiveLayoutDensity(2000, 1200, 2.0f, compact = true, television = false, hasTouchscreen = true), 0.001f)
        assertEquals(1.6f, adaptiveLayoutDensity(2048, 1536, 2.0f, compact = true, television = false, hasTouchscreen = true), 0.001f)

        // 3. 手机横屏 / 竖屏（短边 < 540dp）映射到 960x540 / 540x960 参考基准，兼顾完整内容与触控面积
        assertEquals(2.0f, adaptiveLayoutDensity(2400, 1080, 3.0f, compact = true, television = false, hasTouchscreen = true), 0.001f)
        assertEquals(2.0f, adaptiveLayoutDensity(1920, 1080, 3.0f, compact = true, television = false, hasTouchscreen = true), 0.001f)
        assertEquals(2.0f, adaptiveLayoutDensity(1080, 2400, 3.0f, compact = true, television = false, hasTouchscreen = true), 0.001f)

        // 4. 关闭自适应时忠实返回系统原生 density；非法尺寸抛出 IllegalArgumentException
        assertEquals(3.0f, adaptiveLayoutDensity(2400, 1080, 3.0f, compact = false, television = false, hasTouchscreen = true), 0.001f)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            adaptiveLayoutDensity(0, 1080, 2f, compact = true, television = false, hasTouchscreen = true)
        }

        // 5. 响应式显示语义属性：区分用户主动大字号与窄屏视口
        val phoneLandscape = TvDisplaySettings(textScale = 100, compact = true, layoutWidth = 1200f, layoutHeight = 540f, television = false)
        assertFalse(phoneLandscape.userLargeText)
        assertTrue(phoneLandscape.compactWideLayout)
        assertTrue(phoneLandscape.compactHeight)
        assertFalse(phoneLandscape.portrait)

        val phonePortrait = TvDisplaySettings(textScale = 100, compact = true, layoutWidth = 540f, layoutHeight = 1200f, television = false)
        assertFalse(phonePortrait.userLargeText)
        assertFalse(phonePortrait.compactWideLayout)
        assertFalse(phonePortrait.compactHeight)
        assertTrue(phonePortrait.portrait)

        val accessibleTv = TvDisplaySettings(textScale = 150, compact = true, layoutWidth = 1280f, layoutHeight = 720f, television = true)
        assertTrue(accessibleTv.userLargeText)
        assertFalse(accessibleTv.compactWideLayout)
    }

    @Test fun runtimeCatalogDiskCachePersistsApprovedDynamicSourcesAndSeparatesBySha256() {
        val dir = java.nio.file.Files.createTempDirectory("runtime-disk-swr-test").toFile()
        try {
            val cache = RuntimeCatalogDiskCache(dir, ttlMs = 60_000L)
            val base = Source(
                id = "dyn-4k",
                name = "花卷4K",
                url = "csp_AiNewHuaJuanGuard",
                kind = 3,
                enabled = true,
                spider = "https://example.org/wex.jar",
            )
            val approved = base.copy(
                runtimeSha256 = "a".repeat(64),
                runtimeConfigDigest = base.configDigest,
                runtimeApprovedAt = 1_000L,
            )
            val filters = mapOf("1" to listOf(CatalogFilter("year", "年份", listOf(CatalogFilterOption("2026", "2026")))))
            val page = CatalogPage(
                categories = listOf(Category("1", "臻彩严选")),
                media = listOf(Media("m1", approved.id, "v1", "空枪")),
                page = 1,
                pageCount = 10,
                categoriesProvided = true,
                sourceFilters = filters,
                filtersProvided = true,
            )
            // 未批准动态源绝不读写
            cache.write(base, "1", page)
            assertEquals(null, cache.read(base, "1"))

            cache.write(approved, "1", page)
            val restored = cache.read(approved, "1")
            assertEquals("空枪", restored?.media?.firstOrNull()?.title)
            assertEquals("臻彩严选", restored?.categories?.firstOrNull()?.name)
            assertEquals("2026", restored?.sourceFilters?.get("1")?.firstOrNull()?.options?.firstOrNull()?.value)
            // 运行包 SHA-256 或批准时间变化即刻失效
            assertEquals(null, cache.read(approved.copy(runtimeSha256 = "b".repeat(64)), "1"))
            assertEquals(null, cache.read(approved.copy(runtimeApprovedAt = 2_000L), "1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun parserHealthStorePersistsAcrossInstances() {
        val dir = java.nio.file.Files.createTempDirectory("parser-health-test").toFile()
        try {
            val file = java.io.File(dir, "parser-health.json")
            ParserHealthMemory.attachStore(file)
            ParserHealthMemory.clearOrigin("https://example.org/config.json")
            ParserHealthMemory.recordFailure("https://example.org/config.json", "坏节点")
            ParserHealthMemory.recordSuccess("https://example.org/config.json", "qq", "好节点")
            assertEquals("好节点", ParserHealthMemory.preferred("https://example.org/config.json", "qq"))
            assertTrue("坏节点" in ParserHealthMemory.cooledDown("https://example.org/config.json"))

            // 重绑新 Store 验证磁盘文件内容已真实固化（含强制刷新与重读）
            ParserHealthMemory.flush()
            assertTrue(file.isFile)
            val persistedText = file.readText(Charsets.UTF_8)
            assertTrue(persistedText.contains("好节点"))
            assertTrue(persistedText.contains("坏节点"))
            ParserHealthMemory.clearOrigin("https://example.org/config.json")
            assertEquals(null, ParserHealthMemory.preferred("https://example.org/config.json", "qq"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun vodFallbackLineCandidatesMatchesEpisodeIndexBeforeFirstNonIso() {
        val media = Media(
            id = "m-series",
            sourceId = "s-test",
            remoteId = "2002",
            title = "连续剧测试",
            lines = listOf(
                PlayLine("线A", listOf(Episode("第01集", "a1"), Episode("第02集", "a2"), Episode("第05集", "a5"))),
                PlayLine("线B", listOf(Episode("第1集", "b1"), Episode("第2集", "b2"), Episode("第5集", "b5"))),
            ),
        )
        val candidates = vodFallbackLineCandidates(media, "线A", Episode("第05集", "a5"))
        // 命名略有差异（第05集 vs 第5集）时必须按原集数序号 index=2 精准切到「第5集 / b5」，不能错回第1集
        assertEquals(listOf("线B" to "b5"), candidates.map { it.first to it.second.url })
    }

    @Test fun sourceComputedPropertiesAndLiveRegexesRemainConsistent() {
        val src = Source(
            id = "s1",
            name = "测试源",
            url = "csp_Test",
            kind = 3,
            siteConfig = """{"filterable":1,"searchable":1,"playerType":2}""",
            spider = "https://example.org/s.jar",
        )
        assertTrue(src.filterable)
        assertTrue(src.searchable)
        assertEquals(2, src.playerType)
        assertEquals(src.configDigest, src.configDigest)

        val liveText = "#EXTM3U\n#EXTINF:-1 tvg-id=\"cctv1\" tvg-name=\"CCTV1\" tvg-logo=\"https://img.example.org/1.png\" group-title=\"央视\",CCTV-1\nhttps://live.example.org/1.m3u8\n"
        val channels = CatalogParser.live(liveText, "live-src", "https://live.example.org/")
        assertEquals(1, channels.size)
        assertEquals("央视", channels[0].remark)
        assertEquals("cctv1", channels[0].tvgId)
        assertEquals("CCTV-1", channels[0].title)
    }

    @Test fun isoBlurayDataSourceThrowsEofOnPrematureUpstreamEnd() {
        // 正常读到非零字节或虚拟流已耗尽（remaining==0）不应抛错
        checkNotPrematureIsoEof(1024, 5000L)
        checkNotPrematureIsoEof(-1, 0L)
        // 若仍有剩余虚拟字节（remaining > 0）却提前遭遇上游 END_OF_INPUT（-1），必抛 EOFException 触发播放器自动重连
        org.junit.Assert.assertThrows(java.io.EOFException::class.java) {
            checkNotPrematureIsoEof(-1, 4096L)
        }
    }

    @Test fun indexSourceDetectionAndAggregateSearchQueryWorkAcrossVariants() {
        val numIndex = Source("s-num", "免费分享", "csp_NewDouBanGuard", 3, siteConfig = """{"indexs":1,"searchable":0}""")
        val strIndex = Source("s-str", "豆瓣推荐", "csp_Douban", 3, siteConfig = """{"indexs":"1"}""")
        val boolIndex = Source("s-bool", "榜单", "csp_Douban", 3, siteConfig = """{"indexs":true}""")
        val zeroIndex = Source("s-zero", "普通源", "csp_App", 3, siteConfig = """{"indexs":0}""")
        val defaultSrc = Source("s-def", "默认源", "csp_App", 3)
        assertTrue(numIndex.indexOnly)
        assertTrue(strIndex.indexOnly)
        assertTrue(boolIndex.indexOnly)
        assertFalse(zeroIndex.indexOnly)
        assertFalse(defaultSrc.indexOnly)

        val previewMedia = Media("m1", numIndex.id, "26890814", "宝珠")
        val msearchDoubanId = Media("m-douban", numIndex.id, "msearch:38356260", "宝珠")
        val msearchBlankTitle = Media("m2", zeroIndex.id, "msearch:庆余年第二季", "")
        val msearchBlankId = Media("m-blank-id", zeroIndex.id, "msearch:38356260", "")
        val msearchFlag = Media("m3", zeroIndex.id, "msearch:true", "唐朝诡事录")
        val alreadyHasLines = previewMedia.copy(lines = listOf(PlayLine("直连", listOf(Episode("正片", "https://example.org/a.mp4")))))
        val liveMedia = Media("l1", numIndex.id, "1", "CCTV-1", domain = "live")

        assertTrue(isAggregateSearchMedia(numIndex, previewMedia))
        assertTrue(isAggregateSearchMedia(numIndex, msearchDoubanId))
        assertTrue(isAggregateSearchMedia(zeroIndex, msearchBlankTitle))
        assertTrue(isAggregateSearchMedia(zeroIndex, msearchFlag))
        assertFalse(isAggregateSearchMedia(zeroIndex, previewMedia.copy(sourceId = zeroIndex.id)))
        assertFalse(isAggregateSearchMedia(numIndex, alreadyHasLines))
        assertFalse(isAggregateSearchMedia(numIndex, liveMedia))

        assertEquals("宝珠", aggregateSearchQuery(previewMedia))
        assertEquals("宝珠", aggregateSearchQuery(msearchDoubanId))
        assertEquals("庆余年第二季", aggregateSearchQuery(msearchBlankTitle))
        assertEquals("", aggregateSearchQuery(msearchBlankId))
        assertEquals("唐朝诡事录", aggregateSearchQuery(msearchFlag))
    }

    @Test fun detailUnsupportedPayloadAndBaseSpiderUnsupportedStackAreDetectedAccurately() {
        val src = Source("s-idx", "推荐", "csp_NewDouBanGuard", 3)
        val unsupportedPage = CatalogParser.json("""{"list":[],"_freedeskDetailUnsupported":true}""", src)
        assertTrue(unsupportedPage.detailUnsupported)
        assertTrue(unsupportedPage.media.isEmpty())

        val normalPage = CatalogParser.json("""{"list":[]}""", src)
        assertFalse(normalPage.detailUnsupported)

        val stubSpider = object : com.github.catvod.crawler.Spider() {}
        val baseFailure = try {
            stubSpider.detailContent(arrayListOf("1"))
            error("expected UnsupportedOperationException")
        } catch (failure: UnsupportedOperationException) {
            failure
        }
        assertTrue(isBaseSpiderUnsupported(baseFailure, "detailContent"))
        assertFalse(isBaseSpiderUnsupported(baseFailure, "homeContent"))

        val pluginBug = UnsupportedOperationException("插件内部集合操作异常")
        assertFalse(isBaseSpiderUnsupported(pluginBug, "detailContent"))
    }

    @Test fun spiderMutableListAbiAllowsDetailAndPlayerListMutation() {
        val mutatingSpider = object : com.github.catvod.crawler.Spider() {
            override fun detailContent(ids: List<String>): String {
                @Suppress("UNCHECKED_CAST")
                val mutable = ids as MutableList<String>
                mutable[0] = "mutated-${mutable[0]}"
                return """{"list":[{"vod_id":"${mutable[0]}","vod_name":"测试"}]}"""
            }

            override fun playerContent(flag: String, id: String, vipFlags: List<String>): String {
                @Suppress("UNCHECKED_CAST")
                val mutable = vipFlags as MutableList<String>
                mutable.add("extra")
                return """{"parse":0,"url":"https://example.org/ok.mp4"}"""
            }
        }
        val sourceVipFlags = listOf("iqiyi", "qq")
        val detailOut = mutatingSpider.detailContent(arrayListOf("42"))
        val playerOut = mutatingSpider.playerContent("qq", "1", ArrayList(sourceVipFlags))
        assertTrue(detailOut.contains("mutated-42"))
        assertTrue(playerOut.contains("ok.mp4"))
        assertEquals(listOf("iqiyi", "qq"), sourceVipFlags)
    }

    @Test fun playbackUrlArrayNormalizationAndPluralHeadersAreSupported() {
        val labeled = ResolvedPlayback.parse(
            """{"parse":0,"url":["普清","https://cdn.example.org/low.mp4","原画","//cdn.example.org/4k.mp4"],"headers":{"Referer":"https://pan.example.org/","User-Agent":"PanUA/1.0","X-Null":null}}""",
            "https://example.org/",
        )
        assertEquals("https://cdn.example.org/4k.mp4", labeled.url)
        assertEquals("https://pan.example.org/", labeled.headers["Referer"])
        assertEquals("PanUA/1.0", labeled.headers["User-Agent"])

        val fallbackSecond = playbackResult(
            """{"parse":0,"url":["失效","","超清","https://cdn.example.org/hd.mp4"]}""",
            "https://example.org/",
        )
        assertEquals("https://cdn.example.org/hd.mp4", fallbackSecond.getString("url"))

        val proxyArray = spiderApiWebTask("""{"parse":0,"url":["原画","proxy://do=quark&id=1"]}""")
        assertEquals("proxy://do=quark&id=1", org.json.JSONObject(proxyArray).getString("url"))

        val directArray = extractDirectMediaFallback("""{"url":["原画","http://127.0.0.1:9988/video.m3u8"]}""", "https://example.org/")
        assertEquals("http://127.0.0.1:9988/video.m3u8", directArray?.getString("url"))
    }

    @Test fun sourcePlaybackFailureMapsReadableReasonsWithoutLeakingPrivateTokens() {
        val src = Source("s-pan", "玩偶4K", "csp_AiNewWoggGuard", 3).let {
            it.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = it.configDigest, runtimeApprovedAt = 100L)
        }
        val emptyMsg = sourcePlaybackFailure(src, IllegalArgumentException("来源没有返回播放地址 · https://secret.example/?token=SECRET"))
        assertTrue(emptyMsg.message!!.contains("网盘可能未登录/Cookie失效"))
        assertFalse(emptyMsg.message!!.contains("SECRET"))
        assertFalse(emptyMsg.message!!.contains("https://"))

        val timeoutMsg = sourcePlaybackFailure(src, java.net.SocketTimeoutException("connect https://secret.example?auth=BAD timed out"))
        assertTrue(timeoutMsg.message!!.contains("超时"))
        assertFalse(timeoutMsg.message!!.contains("BAD"))
    }

    @Test fun sourceProxyPassesThroughExternalPublicHlsSegmentsWithoutCorruptingBinaryTs() {
        val hxqParent = mapOf("do" to "hxq", "url" to "http://piccc.cdn.example.com/m3u8/a.m3u8")
        val rawParent = mapOf("do" to "raw", "url" to "https://private.example.com/a.m3u8")
        val tsUrl = "http://piccc.cdn.example.com/m3u8/a/seg_000.ts?sign=abc"

        // 插件 M3U8 代理输出的公网绝对 .ts 应直通由播放器下载，绝不再灌回 do=hxq 文本重写器
        assertEquals(tsUrl, shouldPassThroughExternalHlsReference(tsUrl, hxqParent, 41881))
        // 宿主嗅探私有头模式 do=raw 必须继续经本地代理，不直通
        assertEquals(null, shouldPassThroughExternalHlsReference(tsUrl, rawParent, 41881))
        // proxy://、本机 /proxy?...、以及相对路径均继续交由代理处理
        assertEquals(null, shouldPassThroughExternalHlsReference("proxy://do=hxq&url=x", hxqParent, 41881))
        assertEquals(null, shouldPassThroughExternalHlsReference("http://127.0.0.1:41881/proxy?do=hxq&url=x", hxqParent, 41881))
        assertEquals(null, shouldPassThroughExternalHlsReference("seg_000.ts", hxqParent, 41881))
        // 含内嵌凭证的外链必须被安全边界拒绝
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            shouldPassThroughExternalHlsReference("http://user:pass@piccc.cdn.example.com/a.ts", hxqParent, 41881)
        }
    }

    @Test fun hostHttpMediaRedirectPreservesSameHttpsCloudCookieAndStripsOnHttpDowngrade() {
        val headers = mapOf(
            "Cookie" to "__puus=secret_cookie",
            "Authorization" to "Bearer secret",
            "User-Agent" to "Mozilla/5.0",
            "Referer" to "https://pan.quark.cn/",
        )
        // 同网盘 HTTPS 子域跳转保留 Cookie，但绝不透传 Authorization
        val sameCloud = HostHttp.mediaFollowRedirect(
            "https://dl-pc.quark.cn/file/1",
            "https://pds-cn-hangzhou.quark.cn/chunk/1",
            302,
            headers,
        )
        assertEquals("__puus=secret_cookie", sameCloud.headers["Cookie"])
        assertEquals("Mozilla/5.0", sameCloud.headers["User-Agent"])
        assertFalse(sameCloud.headers.containsKey("Authorization"))

        // 播放流允许 HTTPS -> HTTP 运营商加速节点跳转，但必须彻底剥离 Cookie 与 Authorization
        val httpCdn = HostHttp.mediaFollowRedirect(
            "https://dl-pc.quark.cn/file/1",
            "http://cdn-edge.quark.cn/chunk/1",
            302,
            headers,
        )
        assertEquals("http://cdn-edge.quark.cn/chunk/1", httpCdn.url)
        assertFalse(httpCdn.headers.containsKey("Cookie"))
        assertFalse(httpCdn.headers.containsKey("Authorization"))
        assertEquals("Mozilla/5.0", httpCdn.headers["User-Agent"])

        // 跨站点 HTTPS 跳转也绝不泄露 Cookie
        val otherSite = HostHttp.mediaFollowRedirect(
            "https://dl-pc.quark.cn/file/1",
            "https://other.example.com/video.mp4",
            302,
            headers,
        )
        assertFalse(otherSite.headers.containsKey("Cookie"))
        assertFalse(otherSite.headers.containsKey("Authorization"))
    }

    @Test fun panCloudAutoPrefetchSkipsHeavyCloudLinesButKeepsDirectStreams() {
        val cloud4k = Source("s1", "💓玩偶┃4K💓", "csp_Wogg", 3, origin = "https://example.com/wex.json").let {
            it.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = it.configDigest, runtimeApprovedAt = 1L)
        }
        val fastVod = Source("s2", "💥韩剧┃秒播💥", "csp_Hxq", 3, origin = "https://example.com/wex.json").let {
            it.copy(runtimeSha256 = "b".repeat(64), runtimeConfigDigest = it.configDigest, runtimeApprovedAt = 1L)
        }
        val cms = Source("s3", "普通CMS", "https://cms.example.com/api.php", 1, origin = "https://example.com/cms.json")

        assertTrue(shouldSkipAutoPrefetchPlayback(cloud4k, "夸克原画", "12345++abc"))
        assertTrue(shouldSkipAutoPrefetchPlayback(cloud4k, "115原画", "12345"))
        assertTrue(shouldSkipAutoPrefetchPlayback(fastVod, "夸克原画", "quark://1"))
        assertFalse(shouldSkipAutoPrefetchPlayback(fastVod, "蓝光1080P", "https://cdn.example.com/play.m3u8"))
        assertFalse(shouldSkipAutoPrefetchPlayback(cms, "夸克原画", "https://cdn.example.com/1.mp4"))
        assertEquals("quark", panCloudFamily("夸克原画", ""))
        assertEquals("115", panCloudFamily("115原画", ""))
    }

    @Test fun catalogParserDeduplicatesDuplicateVodIdsAndCategories() {
        val src = Source("s1", "💓虎斑┃4K💓", "csp_Huban", 3, origin = "https://example.com/wex.json")
        val payload = """
            {
              "class": [
                {"type_id": "1", "type_name": "电影"},
                {"type_id": "1", "type_name": "电影重复"},
                {"type_id": "2", "type_name": "剧集"}
              ],
              "list": [
                {"vod_id": "dup-1", "vod_name": "片A"},
                {"vod_id": "dup-1", "vod_name": "片A重复"},
                {"vod_id": "ok-2", "vod_name": "片B"}
              ],
              "page": 1,
              "pagecount": 1
            }
        """.trimIndent()
        val page = CatalogParser.json(payload, src)
        assertEquals(2, page.categories.size)
        assertEquals(listOf("1", "2"), page.categories.map { it.id })
        assertEquals(2, page.media.size)
        assertEquals(listOf("dup-1", "ok-2"), page.media.map { it.remoteId })
    }

    @Test fun runtimeDownloadClientsHaveGenerousTimeoutsAndPreserveRedirectSecurity() {
        assertFalse(HostHttp.downloads.followRedirects)
        assertFalse(HostHttp.downloads.followSslRedirects)
        assertTrue(HostHttp.downloads.connectTimeoutMillis >= 15_000)
        assertTrue(HostHttp.downloads.readTimeoutMillis >= 30_000)
        assertTrue(HostHttp.downloads.callTimeoutMillis >= 60_000)
        assertFalse(HostHttp.downloadsSystemDns.followRedirects)
        assertEquals(okhttp3.Dns.SYSTEM, HostHttp.downloadsSystemDns.dns)
    }

    @Test fun sourceProxyBindsTvBoxPortRangeAndRespondsOkToDoCkProbe() {
        val proxy = SourceProxy(
            invoke = { _, _ -> arrayOf(200, "text/plain", "unused".byteInputStream()) },
            directInvoke = null,
            clock = { 1_000L },
            leaseTtlMs = 60_000L,
            stallTimeoutMs = 10_000L,
            killGraceMs = 5_000L,
            onHardStall = {},
        )
        try {
            assertTrue("Expected port in 9978..9999, got ${proxy.localPort}", proxy.localPort in SourceProxy.TVBOX_PROXY_PORT_RANGE)
            val conn = java.net.URL("http://127.0.0.1:${proxy.localPort}/proxy?do=ck").openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 3_000
            conn.readTimeout = 3_000
            try {
                assertEquals(200, conn.responseCode)
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                assertEquals("ok", body)
            } finally {
                conn.disconnect()
            }
            // 当首选单端口已被占用时应自动回退到系统动态端口而非抛异常
            val fallback = openLocalProxyServer(proxy.localPort..proxy.localPort)
            try {
                assertTrue(fallback.localPort > 0 && fallback.localPort != proxy.localPort)
            } finally {
                fallback.close()
            }
        } finally {
            proxy.close()
        }
    }

    @Test fun sourceProxyExtractsLocalProxyQueryForCurrentPortAndFallbackSentinelPorts() {
        assertEquals("do=hxq&type=hls&url=abc", extractLocalProxyQuery("proxy://do=hxq&type=hls&url=abc", 9978))
        assertEquals("do=hxq&type=hls&url=abc", extractLocalProxyQuery("proxy://?do=hxq&type=hls&url=abc", 9978))
        assertEquals("do=hxq&type=hls&url=abc", extractLocalProxyQuery("http://127.0.0.1:9978/proxy?do=hxq&type=hls&url=abc", 9978))
        assertEquals("do=hxq&type=hls&url=abc", extractLocalProxyQuery("http://localhost:9978/proxy?do=hxq&type=hls&url=abc", 9978))
        // 端口探测失败时插件拼出的 -1 端口或硬编码 9978 端口同样被安全识别并纳管
        assertEquals("do=hxq&type=hls&url=abc", extractLocalProxyQuery("http://127.0.0.1:-1/proxy?do=hxq&type=hls&url=abc", 43210))
        assertEquals("do=hxq&type=hls&url=abc", extractLocalProxyQuery("http://127.0.0.1:9978/proxy?do=hxq&type=hls&url=abc", 43210))
        // 公网地址、非 /proxy 路径、以及无 do= 参数的无关本地端口绝不误拦截
        assertEquals(null, extractLocalProxyQuery("https://cdn.example.com/proxy?do=hxq", 9978))
        assertEquals(null, extractLocalProxyQuery("http://127.0.0.1:9978/other?do=hxq", 9978))
        assertEquals(null, extractLocalProxyQuery("http://127.0.0.1:9978/proxy?foo=bar", 43210))
        assertEquals(null, extractLocalProxyQuery("http://127.0.0.1:8080/proxy?do=hxq", 9978))
    }

    @Test fun spiderProxyDelegatesToLocalProxyForPluginsImplementingLocalProxy() {
        val localOnly = object : com.github.catvod.crawler.Spider() {
            override fun localProxy(params: Map<String, String>): Array<Any> = arrayOf(200, "text/plain", "local-ok")
        }
        val res = localOnly.proxy(mapOf("do" to "hxq"))
        assertEquals(200, res[0])
        assertEquals("local-ok", res[2])

        val base = com.github.catvod.crawler.Spider()
        org.junit.Assert.assertThrows(UnsupportedOperationException::class.java) {
            base.proxy(mapOf("do" to "hxq"))
        }
    }

    @Test fun sourceProxyInfersHlsMimeForTypeHlsAndBase64M3u8Params() {
        val b64M3u8 = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("https://cdn.example.com/m3u8/abc123.m3u8?token=1".toByteArray(Charsets.UTF_8))
        val b64Mp4 = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("https://cdn.example.com/video/movie.mp4".toByteArray(Charsets.UTF_8))
        assertEquals("application/x-mpegURL", inferProxyHlsMime(mapOf("do" to "hxq", "type" to "hls", "url" to b64Mp4)))
        assertEquals("application/x-mpegURL", inferProxyHlsMime(mapOf("do" to "hxq", "type" to "m3u8", "url" to "opaque")))
        assertEquals("application/x-mpegURL", inferProxyHlsMime(mapOf("do" to "hxq", "type" to "mp4list", "url" to "[]")))
        assertEquals("application/x-mpegURL", inferProxyHlsMime(mapOf("do" to "x", "url" to b64M3u8)))
        assertEquals("application/x-mpegURL", inferProxyHlsMime(mapOf("do" to "x", "url" to "https://cdn.example.com/a/b.m3u8?k=1")))
        // 普通 MP4/MKV 代理绝不误判为 HLS
        assertEquals("", inferProxyHlsMime(mapOf("do" to "pan", "url" to b64Mp4)))
        assertEquals("", inferProxyHlsMime(mapOf("do" to "pan", "url" to "https://cdn.example.com/video.mkv")))
    }

    @Test fun extractDirectMediaFallbackRecognizesParseOneDirectStreamsAndM3u8Endpoints() {
        // AppRJ 类插件返回 parse=1 但目标本身就是直连 .m3u8 或 /m3u8/ 动态端点，应直接转为直链并带 HLS MIME
        val directM3u8 = extractDirectMediaFallback(
            """{"parse":1,"url":"https://v.cdnlz21.com/20251114/18698_53b030dc/index.m3u8"}""",
            "http://v.rbotv.cn/",
        )
        assertEquals(0, directM3u8?.optInt("parse"))
        assertEquals("application/x-mpegURL", directM3u8?.optString("mime"))

        val dynamicHls = extractDirectMediaFallback(
            """{"parse":1,"url":"http://43.248.96.62:9090/nby/m3u8/getM3u8?name=jx.example&url=NBY-abc.m3u8"}""",
            "http://v.rbotv.cn/",
        )
        assertEquals(0, dynamicHls?.optInt("parse"))
        assertEquals("application/x-mpegURL", dynamicHls?.optString("mime"))

        // HTML 播放器页面（即使路径含 /m3u8/ 或 query 带 .m3u8）绝不误判为直链
        assertEquals(
            null,
            extractDirectMediaFallback(
                """{"parse":1,"url":"https://player.example.com/m3u8/play.html?url=https://cdn.example.com/a.m3u8"}""",
                "https://player.example.com/",
            ),
        )
        assertEquals(
            null,
            extractDirectMediaFallback(
                """{"parse":1,"url":"https://v.qq.com/x/cover/abc.html"}""",
                "https://v.qq.com/",
            ),
        )
    }

    @Test fun safeHostRuntimeMessageSurvivesObfuscationWithoutLeakingUrls() {
        assertTrue(isSafeHostRuntimeMessage("此来源未启用网页嗅探，请在来源页开启后重试"))
        assertTrue(isSafeHostRuntimeMessage("当前仓库没有可用解析器，请更换线路或检查配置"))
        assertTrue(isSafeHostRuntimeMessage("已自动轮询 3 个解析器均不可用，请切换线路或来源"))
        assertFalse(isSafeHostRuntimeMessage("Failed to connect to https://secret.example/?token=123"))
        assertFalse(isSafeHostRuntimeMessage("java.lang.IllegalArgumentException: unexpected char at 0"))
        assertFalse(isSafeHostRuntimeMessage("此来源未启用网页嗅探 https://secret.example/"))
    }

    @Test fun resolvedPlaybackReadsFormatMimeAndIgnoresNonMimeFormatTokens() {
        val dash = ResolvedPlayback.parse(
            """{"parse":0,"url":"http://127.0.0.1:9978/proxy/11111111-1111-1111-1111-111111111111","format":"application/dash+xml"}""",
            "http://example.com/",
        )
        assertEquals("application/dash+xml", dash.mime)

        val hlsFormat = ResolvedPlayback.parse(
            """{"parse":0,"url":"https://cdn.example.com/stream","format":"application/vnd.apple.mpegurl; charset=utf-8"}""",
            "https://cdn.example.com/",
        )
        assertEquals("application/x-mpegURL", hlsFormat.mime)

        // 旧插件在 format 字段写非 MIME 短名（如 "mp4"）时不应误报"媒体类型无效"
        val nonMimeFormat = ResolvedPlayback.parse(
            """{"parse":0,"url":"https://cdn.example.com/movie.mp4","format":"mp4"}""",
            "https://cdn.example.com/",
        )
        assertEquals("", nonMimeFormat.mime)
    }

    @Test fun sourceProxyInfersDashMimeForBiliAndMpdParams() {
        assertEquals("application/dash+xml", inferProxyMediaMime(mapOf("do" to "biliys", "aid" to "1", "cid" to "2", "type" to "mpd")))
        assertEquals("application/dash+xml", inferProxyMediaMime(mapOf("do" to "bili", "aid" to "1", "cid" to "2")))
        assertEquals("application/dash+xml", inferProxyMediaMime(mapOf("do" to "custom", "type" to "dash")))
        assertEquals("application/dash+xml", inferProxyMediaMime(mapOf("do" to "custom", "url" to "https://cdn.example.com/v.mpd?k=1")))
        assertEquals("application/x-mpegURL", inferProxyMediaMime(mapOf("do" to "hxq", "type" to "hls", "url" to "abc")))
        assertEquals("", inferProxyMediaMime(mapOf("do" to "pan", "url" to "https://cdn.example.com/v.mkv")))
    }

    @Test fun hostHttpCanonicalMediaHeadersDeduplicatesAndNormalizesHeaderCasing() {
        val normalized = HostHttp.canonicalMediaHeaders(
            linkedMapOf(
                "user-agent" to "OldUA",
                "User-Agent" to "Mozilla/5.0",
                "referer" to "https://www.bilibili.com",
                "range" to "bytes=0-4527",
            )
        )
        assertEquals(3, normalized.size)
        assertEquals("Mozilla/5.0", normalized["User-Agent"])
        assertEquals("https://www.bilibili.com", normalized["Referer"])
        assertEquals("bytes=0-4527", normalized["Range"])
    }

    @Test fun catalogParserFiltersToleratesMissingNameAndKeepsSafetyLimits() {
        val source = Source("s-mofang", "魔方影视", "csp_AppGet", 3)
        // AppGet 等源常在 filters 中夹带缺少 name 或空 value 数组的筛选行，不应炸毁整页海报
        val raw = """{
            "class":[{"type_id":"","type_name":"空占位"},{"type_id":"1","type_name":"电影"}],
            "list":[{"vod_id":"101","vod_name":"测试片"}],
            "filters":{
                "1":[
                    {"key":"area","value":[{"n":"大陆","v":"cn"},{"name":"香港","value":"hk"}]},
                    {"key":"empty_vals","name":"空数组","value":[]},
                    {"key":"area","name":"重复key","value":[{"n":"重复","v":"dup"}]},
                    {"key":"year","title":"年份","value":[{"n":"2026","v":"2026"}]}
                ]
            }
        }"""
        val page = CatalogParser.json(raw, source)
        assertEquals(listOf("1"), page.categories.map { it.id })
        assertEquals(1, page.media.size)
        val filters = page.sourceFilters.getValue("1")
        assertEquals(2, filters.size)
        assertEquals("area", filters[0].name)
        assertEquals(listOf(CatalogFilterOption("大陆", "cn"), CatalogFilterOption("香港", "hk")), filters[0].options)
        assertEquals("年份", filters[1].name)

        // 安全上限契约依然生效：超长标签必须拒绝
        val tooLong = """{"filters":{"1":[{"key":"sort","name":"排序","value":[{"n":"${"x".repeat(129)}","v":"1"}]}]},"list":[]}"""
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CatalogParser.json(tooLong, source)
        }
    }

    @Test fun sourceRuntimeResolvesNestedRelativeUrlsInJsonExtAndAllowsLargeDetailReplies() {
        val extJson = """{"appName":"电影天堂","site":"./lib/app_dytt.txt","other":"../cfg/a.json","keep":"https://a.example/x"}"""
        val resolved = org.json.JSONObject(resolveExtendRelativeUrls(extJson, "https://example.org/tv/config.json"))
        assertEquals("https://example.org/tv/lib/app_dytt.txt", resolved.getString("site"))
        assertEquals("https://example.org/cfg/a.json", resolved.getString("other"))
        assertEquals("https://a.example/x", resolved.getString("keep"))

        assertEquals("https://example.org/tv/sub.txt", resolveExtendRelativeUrls("./sub.txt", "https://example.org/tv/config.json"))
        assertEquals(4 * 1024 * 1024, runtimeReplyByteLimitFor("detail"))
        assertEquals(1024 * 1024, runtimeReplyByteLimitFor("home"))
        assertEquals(256 * 1024, RUNTIME_INLINE_REPLY_BYTES)
    }

    @Test fun remoteProtectedShellBootstrapRecognizedWhilePreservingUnpackagedNativeSafety() {
        val bootstrap = RuntimeInspection(
            sha256 = "c".repeat(64),
            bytes = 22_859,
            md5Checked = false,
            dexCount = 1,
            classCount = 122,
            siteClassFound = true,
            nativeAbis = emptyList(),
            protectedPayload = false,
            nativeLoading = true,
            hasInitClass = true,
            remoteProtectedBootstrap = true,
        )
        assertTrue(bootstrap.remoteProtectedDexExecutable)
        assertTrue(bootstrap.executable)
        assertEquals("远程保护壳 DEX", bootstrap.tierLabel)

        // 无远程保护壳引导特征（缺少 DexClassLoader/引导载荷或缺少 Init 类）仍必须严守不可执行契约
        val plainUnpackaged = bootstrap.copy(remoteProtectedBootstrap = false)
        assertFalse(plainUnpackaged.remoteProtectedDexExecutable)
        assertFalse(plainUnpackaged.executable)
        val noInit = bootstrap.copy(hasInitClass = false)
        assertFalse(noInit.remoteProtectedDexExecutable)
        assertFalse(noInit.executable)
    }

    @Test fun proxyHlsMimeInferenceAndStartupLineFallbackCoverMalformedManifestAndDns() {
        assertEquals("application/x-mpegURL", inferProxyMediaMime(mapOf("do" to "Hxq", "id" to "abc")))
        assertEquals("application/x-mpegURL", inferProxyMediaMime(mapOf("do" to "Adm3u8", "url" to "123")))
        assertEquals("application/dash+xml", inferProxyMediaMime(mapOf("do" to "biliys", "type" to "mpd")))

        assertTrue(shouldTriggerVodStartupLineFallback(
            errorCode = androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            unrecognizedContainer = false,
            httpStatus = null,
            unresolvableHost = false,
        ))
        assertTrue(shouldTriggerVodStartupLineFallback(
            errorCode = androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            unrecognizedContainer = false,
            httpStatus = null,
            unresolvableHost = true,
        ))
        assertFalse(shouldTriggerVodStartupLineFallback(
            errorCode = androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            unrecognizedContainer = false,
            httpStatus = null,
            unresolvableHost = false,
        ))
    }

    @Test fun panCloudHomophonesAndPrioritizedFallbackReachDirectLineBehindMultipleCloudLines() {
        assertEquals("quark", panCloudFamily("夸夸原畫"))
        assertEquals("quark", panCloudFamily("夸夸無限"))
        assertEquals("xunlei", panCloudFamily("讯蕾原畫"))
        assertEquals("", panCloudFamily("BD5播放"))

        val media = Media(
            id = "m-lbv",
            sourceId = "s-lbv",
            remoteId = "r-lbv",
            title = "一切如你所见",
            domain = "vod",
            lines = listOf(
                PlayLine("夸夸原畫", listOf(Episode("1080p", "quark://1"))),
                PlayLine("夸夸無限", listOf(Episode("1080p", "quark://2"))),
                PlayLine("讯蕾原畫", listOf(Episode("1080p", "xunlei://3"))),
                PlayLine("夸夸智能", listOf(Episode("1080p", "quark://4"))),
                PlayLine("BD5播放", listOf(Episode("正片", "https://direct.example/play.m3u8"))),
            ),
        )
        val prioritized = prioritizeVodFallbackLines(media, "夸夸原畫", media.lines[0].episodes[0])
        assertEquals(listOf("BD5播放", "讯蕾原畫"), prioritized.map { it.first })
    }

    @Test fun vodStartupHttp404SkipsReconnectAndExhaustedMidstreamReconnectTriggersLineFallback() {
        // 首帧 404 且存在备用线路：直接跳过原位重连，立即进入自动换线，避免死磕坏链
        assertTrue(shouldSkipVodReconnectForLineFallback(
            currentPositionMs = 0L,
            hasFallbackLines = true,
            errorCode = androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            unrecognizedContainer = false,
            httpStatus = 404,
            unresolvableHost = false,
        ))
        // 首帧瞬时连接超时：先允许原位重连，不直接跳过
        assertFalse(shouldSkipVodReconnectForLineFallback(
            currentPositionMs = 0L,
            hasFallbackLines = true,
            errorCode = androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            unrecognizedContainer = false,
            httpStatus = null,
            unresolvableHost = false,
        ))
        // 播放中途（pos > 0）遇到断流：先原位重连，重连耗尽后自动带进度换线续播
        assertFalse(shouldFallbackVodLineAfterError(
            currentPositionMs = 120_000L,
            startupLineFallbackEligible = false,
            reconnectExhausted = false,
            errorCode = androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        ))
        assertTrue(shouldFallbackVodLineAfterError(
            currentPositionMs = 120_000L,
            startupLineFallbackEligible = false,
            reconnectExhausted = true,
            errorCode = androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        ))
        // 解码器错误（4000..4999）不属于网络/清单断流换线条件（走画质/软解降档）
        assertFalse(shouldFallbackVodLineAfterError(
            currentPositionMs = 120_000L,
            startupLineFallbackEligible = false,
            reconnectExhausted = true,
            errorCode = androidx.media3.common.PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        ))
    }

    @Test fun danmakuRegexFreeParserMatchesXmlIqiyiAndEmojiCleanup() {
        assertEquals("前方 高能", DanmakuParser.cleanDanmakuText("  前方[捂脸]   高能[doge]  "))
        assertEquals("", DanmakuParser.cleanDanmakuText("[色]  [狗头]"))
        assertEquals("保留[超过六个字不删除]标签", DanmakuParser.cleanDanmakuText("保留[超过六个字不删除]标签"))

        val xml = """<i><d p="12.5,1,25,16711680,0,0,0,0">第一条 &amp; 测试[捂脸]</d><D P="2.0,5,25,65280">顶部弹幕</D></i>"""
        val parsed = DanmakuParser.parseXml(xml)
        assertEquals(2, parsed.size)
        assertEquals(2_000L, parsed[0].timeMs)
        assertEquals(5, parsed[0].mode)
        assertEquals(0x00FF00, parsed[0].colorRgb)
        assertEquals("顶部弹幕", parsed[0].text)
        assertEquals(12_500L, parsed[1].timeMs)
        assertEquals(0xFF0000, parsed[1].colorRgb)
        assertEquals("第一条 & 测试", parsed[1].text)

        val iqiyi = """<danmu><bulletInfo><content>燃起来了[666]</content><showTime>3.5</showTime><color>00aaff</color><position>1</position></bulletInfo></danmu>"""
        val iqParsed = DanmakuParser.parseIqiyiXml(iqiyi)
        assertEquals(1, iqParsed.size)
        assertEquals(3_500L, iqParsed[0].timeMs)
        assertEquals(5, iqParsed[0].mode)
        assertEquals(0x00AAFF, iqParsed[0].colorRgb)
        assertEquals("燃起来了", iqParsed[0].text)
    }

    @Test fun epgStreamingParserBlocksCustomEntityInGzipAndPlaintext() {
        val evilXml = """<?xml version="1.0"?><!DOCTYPE tv [<!ENTITY xxe "boom">]><tv></tv>""".toByteArray(Charsets.UTF_8)
        assertTrue(runCatching { EpgParser.parse(evilXml) }.isFailure)

        val gzOut = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gzOut).use { it.write(evilXml) }
        assertTrue(runCatching { EpgParser.parse(gzOut.toByteArray()) }.isFailure)
    }

    @Test fun doviFusedTransformDelegatesCleanlyForDualTrackBluray() {
        var probeCalls = 0
        var convertCalls = 0
        val mockBackend = object : RpuTransformBackend {
            override val isNativeAvailable: Boolean = true
            override val version: String = "mock-fused"
            override fun probeRpu(data: ByteArray, offset: Int, length: Int): RpuProbeResult {
                probeCalls++
                return RpuProbeResult(valid = true, profile = 7, isFel = false, hasCm40 = true, hasL5 = false)
            }
            override fun convertP7ToP81(data: ByteArray, offset: Int, length: Int, removeL5: Boolean): ByteArray? {
                convertCalls++
                return byteArrayOf(0x7C, 0x01, 0x08, 0x01)
            }
            override fun extractL1Pq(data: ByteArray, offset: Int, length: Int, outL1: IntArray): Boolean = false
        }
        val coordinator = BlurayDvSessionCoordinator(
            DolbyVisionInterceptConfig(
                mediaId = "m-dv-fused",
                route = DolbyVisionP7Route.CONVERT_P7_TO_P81,
                removeL5 = true,
                snoopL1ForSingleLayer = false,
                backend = mockBackend,
            )
        )
        coordinator.registerElTrack()
        coordinator.offerElRpu(100_000L, byteArrayOf(0x7C, 0x01, 0x07))
        var upgraded = false
        var emitted: ByteArray? = null
        coordinator.onBlFrame(
            blBytes = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x26, 0x01),
            timeUs = 100_000L,
            flags = 1,
            sink = object : BlurayBlFrameSink {
                override fun onUpgradeToDvP81() { upgraded = true }
                override fun emitFrame(bytes: ByteArray, timeUs: Long, flags: Int) { emitted = bytes.copyOf() }
            },
        )
        assertTrue(upgraded)
        assertEquals(1, probeCalls)
        assertEquals(1, convertCalls)
        assertEquals(6 + 4 + 4, emitted?.size)
    }

    @Test fun stableListAndDomainStatesPreserveStructuralEquality() {
        val m1 = Media("id-1", "src-1", "r-1", "测试影片")
        val a = StableList(listOf(m1))
        val b = StableList(listOf(m1))
        assertEquals(a, b)
        assertEquals(1, a.size)
        assertEquals("测试影片", a[0].title)

        val nav1 = NavigationUiState(page = "影视", activeRepository = "repo-a")
        val nav2 = NavigationUiState(page = "影视", activeRepository = "repo-a")
        val chrome1 = ChromeStatusState(busy = false, message = "ok")
        val chrome2 = ChromeStatusState(busy = true, message = "loading")
        assertEquals(nav1, nav2)
        assertFalse(chrome1 == chrome2)
    }

    @Test fun catalogHttpUrlNormalizesUnencodedChineseAndSpacesWhileKeepingSecurityBoundary() {
        val chineseUrl = CatalogParser.httpUrl("https://config.example.invalid/示例专区")
        assertTrue(chineseUrl.startsWith("https://config.example.invalid/"))
        assertFalse(chineseUrl.contains(' '))

        val spacedUrl = CatalogParser.httpUrl("https://config.example.invalid/jk/示例线路 a")
        assertTrue(spacedUrl.startsWith("https://config.example.invalid/jk/"))
        assertTrue(spacedUrl.contains("%20"))

        val relativeWithSpace = CatalogParser.httpUrl("./jk/备用 源", "https://config.example.invalid/tv")
        assertTrue(relativeWithSpace.startsWith("https://config.example.invalid/jk/"))
        assertTrue(relativeWithSpace.contains("%20"))

        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CatalogParser.httpUrl("https://user:pass@config.example.invalid/示例")
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            CatalogParser.httpUrl("file:///etc/hosts")
        }
    }

    @Test fun runtimePackageAllows24MiBSingleDexAndFlagsForegroundPopupGate() {
        assertEquals(24 * 1024 * 1024, RuntimePackage.MAX_ENTRY_BYTES)
        val inspection = RuntimeInspection(
            sha256 = "a".repeat(64),
            bytes = 4_800_000,
            md5Checked = false,
            dexCount = 1,
            classCount = 100,
            siteClassFound = true,
            nativeAbis = listOf("arm64-v8a", "armeabi-v7a"),
            protectedPayload = false,
            nativeLoading = true,
            requiresForegroundPopup = true,
        )
        assertTrue(inspection.summary.contains("前台广告弹窗门控"))
        assertTrue(isSafeHostRuntimeMessage("该第三方运行包内置前台广告弹窗门控，无法在独立后台进程正常解析播放，请切换其他接口"))
    }

    @Test fun floatingToastSuppressesRoutineSuccessAndKeepsErrorsAndActionPrompts() {
        assertEquals(2_200L, FLOATING_TOAST_DURATION_MS)
        assertEquals(1_800L, TOP_BANNER_DURATION_MS)

        // 常规操作成功态与列表态不再弹浮层打扰观感
        assertFalse(shouldShowFloatingToast(""))
        assertFalse(shouldShowFloatingToast("   "))
        assertFalse(shouldShowFloatingToast("已切换内容仓库，旧仓收藏与历史保留"))
        assertFalse(shouldShowFloatingToast("已启用仓库；其来源已加入影视、直播和搜索范围"))
        assertFalse(shouldShowFloatingToast("已停用 3 个明确不兼容源"))
        assertFalse(shouldShowFloatingToast("已批量批准「demo.jar」下 5 个子源（绑定 SHA-256）"))
        assertFalse(shouldShowFloatingToast("已保存目录读取授权"))
        assertFalse(shouldShowFloatingToast("已重新读取本地收藏、历史和来源"))
        assertFalse(shouldShowFloatingToast("诊断已导出，内容与预览一致"))
        assertFalse(shouldShowFloatingToast("检测到同目录字幕：movie.ass（可在播放器字幕中挂载）"))

        // 异常、警告、不兼容与需用户确认的关键提示必须保留
        assertTrue(shouldShowFloatingToast("详情读取超时，请重试"))
        assertTrue(shouldShowFloatingToast("来源解析失败：接口超时"))
        assertTrue(shouldShowFloatingToast("已启用 3 个兼容动态源，另有 2 个不兼容（可在来源页查看）"))
        assertTrue(shouldShowFloatingToast("该第三方运行包内置前台广告弹窗门控，无法在独立后台进程正常解析播放，请切换其他接口"))
        assertTrue(shouldShowFloatingToast("收到手机推送的配置，请确认导入"))
        assertTrue(shouldShowFloatingToast("迁移包已保存：/storage/emulated/0/Download/Freedesk-TV-migration.json"))
        assertTrue(shouldShowFloatingToast("局域网权限未开启，NAS 与局域网直播可能无法连接"))
    }

    @Test fun touchNavigationAutoCollapsesRailAndMapsBackActionsCleanly() {
        // 平板/手机与触控模式下选定模块后自动折叠悬浮侧栏；纯 TV 遥控器键盘模式保持焦点驱动
        assertTrue(shouldAutoCollapseRailOnSelect(television = false, isTouchMode = false))
        assertTrue(shouldAutoCollapseRailOnSelect(television = false, isTouchMode = true))
        assertTrue(shouldAutoCollapseRailOnSelect(television = true, isTouchMode = true))
        assertFalse(shouldAutoCollapseRailOnSelect(television = true, isTouchMode = false))

        // 触屏返回优先级：关闭详情 -> 收起展开的侧栏 -> 非首页返回首页 -> 首页已收起时交由系统退出
        assertEquals(TouchRootBackAction.CLOSE_DETAIL, touchRootBackAction(detail = true, railExpanded = true, home = false))
        assertEquals(TouchRootBackAction.COLLAPSE_RAIL, touchRootBackAction(detail = false, railExpanded = true, home = true))
        assertEquals(TouchRootBackAction.COLLAPSE_RAIL, touchRootBackAction(detail = false, railExpanded = true, home = false))
        assertEquals(TouchRootBackAction.GO_HOME, touchRootBackAction(detail = false, railExpanded = false, home = false))
        assertEquals(TouchRootBackAction.SYSTEM, touchRootBackAction(detail = false, railExpanded = false, home = true))
    }
}
