package com.freedesk.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class Batch1EnhancementTest {

    @Test
    fun configEnvelopeDecodesStarBase64AndAesCbcHex() {
        val sampleJson = """{"sites":[{"key":"k1","name":"测试站","type":1,"api":"https://example.com/api.php/provide/vod"}]}"""

        // 1. 伪装图片二进制/字符串前缀 + "**" + Base64
        val b64 = Base64.getEncoder().encodeToString(sampleJson.toByteArray(Charsets.UTF_8))
        val starWrapped = "PNG_FAKE_HEADER_89504E47**$b64"
        val decodedStar = ConfigEnvelopeDecoder.decode(starWrapped)
        assertEquals("base64-star", decodedStar.format)
        assertEquals(sampleJson, decodedStar.text)

        // 2. TVBox 标准 AES-128-CBC 十六进制密文（2423...2324...13字节IV）
        val encryptedHex = ConfigEnvelopeDecoder.encodeTvBoxAesCbcHexForTest(sampleJson, "freedeskKey", "1734150000000")
        val decodedAes = ConfigEnvelopeDecoder.decode(encryptedHex)
        assertEquals("aes-128-cbc", decodedAes.format)
        assertEquals(sampleJson, decodedAes.text)

        // 3. 完整走 CatalogParser.import 验证加密仓可直接解析出站点与网络规则
        val imported = CatalogParser.import(encryptedHex, "https://example.com/box.json")
        assertEquals(1, imported.sources.size)
        assertEquals("测试站", imported.sources.first().name)
        assertTrue(imported.warnings.any { it.contains("aes-128-cbc") })
    }

    @Test
    fun networkRulesParserAndStoreMatchHostsAdsAndRules() {
        val raw = JSONObject(
            """
            {
              "hosts": ["api.example.com=1.2.3.4", "*.cdn.test=5.6.7.8"],
              "doh": [{"name": "Ali", "url": "https://dns.alidns.com/dns-query", "ips": ["223.5.5.5"]}],
              "rules": [{"name": "去广告", "hosts": ["*.vod.test"], "regex": ["adjump", "15.0"]}],
              "ads": ["ad.bad.com", "*.tracker.net"]
            }
            """.trimIndent()
        )
        val bundle = NetworkRuleParser.parse(raw)
        assertEquals(listOf("1.2.3.4"), bundle.hosts["api.example.com"])
        assertEquals(1, bundle.doh.size)
        assertEquals(1, bundle.rules.size)
        assertTrue("ad.bad.com" in bundle.ads)
        assertTrue("tracker.net" in bundle.ads)

        NetworkRulesStore.setInMemoryForTest(bundle, dohEnabled = true)
        assertEquals(listOf("1.2.3.4"), NetworkRulesStore.lookupHostMappings("API.EXAMPLE.COM"))
        assertEquals(listOf("5.6.7.8"), NetworkRulesStore.lookupHostMappings("node1.cdn.test"))
        assertTrue(NetworkRulesStore.isAdHost("sub.ad.bad.com"))
        assertTrue(NetworkRulesStore.isAdHost("a.b.tracker.net"))
        assertFalse(NetworkRulesStore.isAdHost("good.example.com"))
        assertEquals(1, NetworkRulesStore.rulesForHost("edge.vod.test").size)
    }

    @Test
    fun dnsWireCodecRoundTripsARecord() {
        val query = LightweightDohResolver.encodeDnsQueryA("example.com")
        assertNotNull(query)
        // 构造带压缩指针 (0xC0 0x0C) 的 Type A (93.184.216.34) 模拟响应包
        val response = byteArrayOf(
            0x00, 0x00, 0x81.toByte(), 0x80.toByte(),
            0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00,
            0x07, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            0x03, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0x00,
            0x00, 0x01, 0x00, 0x01,
            0xC0.toByte(), 0x0C,
            0x00, 0x01, 0x00, 0x01,
            0x00, 0x00, 0x00, 0x3C,
            0x00, 0x04,
            93, 184.toByte(), 216.toByte(), 34,
        )
        val addrs = LightweightDohResolver.decodeDnsResponseA(response)
        assertEquals(1, addrs.size)
        assertEquals("93.184.216.34", addrs.first().hostAddress)
    }

    @Test
    fun m3u8AdFilterRemovesAdSegmentsAndProtectsAgainstOverFiltering() {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:10
            #EXTINF:6.0,
            seg_001.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:15.0,
            https://cdn.vod.test/adjump/promo_01.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:6.0,
            seg_002.ts
            #EXTINF:6.0,
            seg_003.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val rule = PlaybackRule("ad", listOf("*.vod.test"), listOf("adjump"))
        val filtered = M3u8AdFilter.filter(playlist, "https://edge.vod.test/index.m3u8", listOf(rule))
        assertEquals(1, filtered.removedSegments)
        assertFalse(filtered.text.contains("promo_01.ts"))
        assertTrue(filtered.text.contains("seg_001.ts"))
        assertTrue(filtered.text.contains("seg_003.ts"))

        // 安全护栏：匹配全部切片（>60%）时自动放弃剔除保护正片
        val overRule = PlaybackRule("bad", listOf("*"), listOf("\\.ts"))
        val guarded = M3u8AdFilter.filter(playlist, "https://edge.vod.test/index.m3u8", listOf(overRule))
        assertEquals(0, guarded.removedSegments)
        assertEquals(playlist, guarded.text)
    }

    @Test
    fun searchSchedulerPrioritizesFastSourcesAndCoolsDownFailures() {
        SourceSearchScheduler.clearForTest()
        val slow = Source("s_slow", "慢源", "https://a.test", 1)
        val fast = Source("s_fast", "快源", "https://b.test", 1)
        val broken = Source("s_broken", "故障源", "https://c.test", 1)
        val now = 1_000_000L

        SourceSearchScheduler.recordSuccess(slow.id, 4_500L)
        SourceSearchScheduler.recordSuccess(fast.id, 180L)
        SourceSearchScheduler.recordFailure(broken.id, now)
        SourceSearchScheduler.recordFailure(broken.id, now + 1000L)

        val ordered = SourceSearchScheduler.prioritize(listOf(broken, slow, fast), nowMs = now + 5_000L)
        assertEquals(listOf("s_fast", "s_slow", "s_broken"), ordered.map { it.id })

        // 片名归一化与跨源共享片头记忆键
        assertEquals("银翼追光", SourceSearchScheduler.normalizeMediaTitle("【4K原画】银翼追光 第1季 4K HDR10 国语中字"))
        assertEquals(
            SourceSearchScheduler.skipMemoryKey("银翼追光 4K HDR"),
            SourceSearchScheduler.skipMemoryKey("【蓝光】银翼追光 (1080P)"),
        )
    }

    @Test
    fun skipMemoryAndFastSwitchMatchingWorkAcrossSources() {
        SkipMemoryStore.resetForTest()
        SkipMemoryStore.save("银翼追光 4K 原画", introMs = 90_000L, outroMs = 130_000L, enabled = true)
        val fetched = SkipMemoryStore.get("【蓝光】银翼追光")
        assertNotNull(fetched)
        assertEquals(90_000L, fetched!!.introMs)
        assertEquals(130_000L, fetched.outroMs)
        SkipMemoryStore.clear("银翼追光")
        assertNull(SkipMemoryStore.get("银翼追光"))

        val target = Media(
            id = "m2",
            sourceId = "src2",
            remoteId = "r2",
            title = "银翼追光",
            lines = listOf(
                PlayLine(
                    "夸克 4K",
                    listOf(
                        Episode("E01", "https://x/1.mkv"),
                        Episode("E02", "https://x/2.mkv"),
                        Episode("E03", "https://x/3.mkv"),
                    )
                )
            )
        )
        val matched = SourceSearchScheduler.matchEpisodeForFastSwitch(target, "第03集")
        assertNotNull(matched)
        assertEquals("E03", matched!!.second.name)
        assertEquals(800_000_000L, SourceSearchScheduler.parseContentRangeTotal("bytes 0-1048575/800000000"))
        assertTrue(SourceSearchScheduler.isEligibleSegmentedRangeUrl("https://cdn.example.com/movie.mkv"))
        assertFalse(SourceSearchScheduler.isEligibleSegmentedRangeUrl("https://cdn.example.com/live/index.m3u8"))
        assertFalse(SourceSearchScheduler.isEligibleSegmentedRangeUrl("http://127.0.0.1:9978/proxy/abc"))
    }
}
