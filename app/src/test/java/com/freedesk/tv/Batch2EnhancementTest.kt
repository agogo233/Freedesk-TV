package com.freedesk.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.TimeZone
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Batch2EnhancementTest {

    @Test
    fun jsModulePreprocessorTranspilesEsmAndJsEvalReturn() {
        val esm = """
            import CryptoJS from 'crypto-js';
            import * as cheerio from 'cheerio';
            import { load as parseHtml, md5 } from 'assets://js/lib/cat.js';
            export function home(filter) { return '{}'; }
            export const siteName = 'demo';
            export default { home };
        """.trimIndent()
        val out = JsModulePreprocessor.preprocess(esm)
        assertTrue(out.contains("""var CryptoJS = require("crypto-js");"""))
        assertTrue(out.contains("""var cheerio = require("cheerio");"""))
        assertTrue(out.contains("""var { load: parseHtml, md5 } = require("assets://js/lib/cat.js");"""))
        assertTrue(out.contains("function home(filter)"))
        assertTrue(out.contains("module.exports = { home };"))
        assertTrue(out.contains("exports.home = home;"))
        assertTrue(out.contains("exports.siteName = siteName;"))

        val catJs = """
            function __jsEvalReturn() { return { home: function() { return "{}"; } }; }
            export default __jsEvalReturn;
        """.trimIndent()
        val catOut = JsModulePreprocessor.preprocess(catJs)
        assertTrue(catOut.contains("typeof __jsEvalReturn === 'function'"))
    }

    @Test
    fun jsCryptoBridgeSupportsHashBase64AndAesRoundTrip() {
        val md5 = JsCryptoBridge.handle(JSONObject().put("op", "md5").put("data", "hello").toString())
        assertEquals("5d41402abc4b2a76b9719d911017c592", md5)

        val sha256 = JsCryptoBridge.handle(JSONObject().put("op", "sha256").put("data", "hello").toString())
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", sha256)

        val b64 = JsCryptoBridge.handle(JSONObject().put("op", "b64enc").put("data", "Freedesk-TV").toString())
        assertEquals("RnJlZWRlc2stVFY=", b64)
        val decoded = JsCryptoBridge.handle(JSONObject().put("op", "b64dec").put("data", b64).toString())
        assertEquals("Freedesk-TV", decoded)

        val enc = JsCryptoBridge.handle(
            JSONObject()
                .put("op", "aesenc")
                .put("data", "secret-4k-token")
                .put("key", "1234567890abcdef")
                .put("iv", "abcdef1234567890")
                .put("mode", "CBC")
                .put("encoding", "base64")
                .toString(),
        )
        assertTrue(enc.isNotBlank())
        val dec = JsCryptoBridge.handle(
            JSONObject()
                .put("op", "aesdec")
                .put("data", enc)
                .put("key", "1234567890abcdef")
                .put("iv", "abcdef1234567890")
                .put("mode", "CBC")
                .put("encoding", "base64")
                .toString(),
        )
        assertEquals("secret-4k-token", dec)
    }

    @Test
    fun jsScopedStoragePersistsAndIsolatesPerFile() {
        val tmp = File.createTempFile("js-storage-test-", ".json").apply { delete() }
        try {
            val s1 = JsScopedStorage(tmp)
            s1.handle(JSONObject().put("op", "set").put("key", "token").put("value", "abc123").toString())
            val got = JSONObject(s1.handle(JSONObject().put("op", "get").put("key", "token").toString()))
            assertTrue(got.getBoolean("found"))
            assertEquals("abc123", got.getString("value"))

            // 重新实例读取磁盘持久化数据
            val s2 = JsScopedStorage(tmp)
            val reloaded = JSONObject(s2.handle(JSONObject().put("op", "get").put("key", "token").toString()))
            assertTrue(reloaded.getBoolean("found"))
            assertEquals("abc123", reloaded.getString("value"))

            s2.handle(JSONObject().put("op", "remove").put("key", "token").toString())
            val removed = JSONObject(s2.handle(JSONObject().put("op", "get").put("key", "token").toString()))
            assertFalse(removed.getBoolean("found"))
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun builtinRuleEngineRecognizesBuiltinSpidersAndParsesPushAndXbpq() {
        val pushSource = Source(id = "src-push", name = "推送", kind = 3, url = "csp_Push")
        assertTrue(BuiltinRuleEngine.isBuiltinSupported(pushSource))
        assertTrue(BuiltinRuleEngine.shouldHandle(pushSource))
        assertTrue(pushSource.supported)

        val pushPage = BuiltinRuleEngine.handlePush(pushSource, "测试4K\$https://example.com/demo.m3u8", "")
        assertEquals(1, pushPage.media.size)
        assertEquals("测试4K", pushPage.media.first().title)
        assertEquals("https://example.com/demo.m3u8", pushPage.media.first().lines.first().episodes.first().url)

        val rule = JSONObject()
            .put("分类", "电影\$1#电视剧\$2#动漫\$4")
            .put("数组", "<div class=\"card\">&&</div>")
            .put("标题", "title=\"&&\"")
            .put("图片", "data-original=\"&&\"")
            .put("副标题", "<em>&&</em>")
            .put("链接", "href=\"&&\"")
        val cats = BuiltinRuleEngine.parseXbpqCategories(rule)
        assertEquals(3, cats.size)
        assertEquals("电影", cats[0].name)
        assertEquals("1", cats[0].id)

        val html = """
            <div class="card"><a href="/vod/101.html" title="流浪地球2"><img data-original="/pic/101.jpg"/><em>4K HDR</em></a></div>
            <div class="card"><a href="/vod/102.html" title="三体"><img data-original="https://cdn.example.com/102.jpg"/><em>全30集</em></a></div>
        """.trimIndent()
        val list = BuiltinRuleEngine.parseXbpqMediaList(html, "https://site.example.com/index.html", "xbpq-1", rule, rule.getString("数组"))
        assertEquals(2, list.size)
        assertEquals("流浪地球2", list[0].title)
        assertEquals("https://site.example.com/pic/101.jpg", list[0].poster)
        assertEquals("4K HDR", list[0].remark)
        assertEquals("https://site.example.com/vod/101.html", list[0].remoteId)
    }

    @Test
    fun liveProtocolAndCatchupEngineHandlesUdpxyAndTemplates() {
        assertEquals("rtmp://live.example.com/app/stream", LiveCatchupAndProtocol.normalizeLiveUrl("rtmp://live.example.com/app/stream"))
        assertEquals("rtsp://192.168.1.2:554/ch1", LiveCatchupAndProtocol.normalizeLiveUrl("rtsp://192.168.1.2:554/ch1"))
        assertEquals("rtp://239.0.0.1:5000", LiveCatchupAndProtocol.normalizeLiveUrl("rtp://239.0.0.1:5000"))

        assertEquals("http://192.168.1.1:4022", LiveCatchupAndProtocol.normalizeUdpxyBase("http://192.168.1.1:4022/"))
        assertEquals("", LiveCatchupAndProtocol.normalizeUdpxyBase("ftp://192.168.1.1:4022"))
        assertEquals(
            "http://192.168.1.1:4022/rtp/239.0.0.1:5000",
            LiveCatchupAndProtocol.rewriteMulticastWithUdpxy("rtp://239.0.0.1:5000", "http://192.168.1.1:4022/"),
        )
        assertEquals(
            "http://192.168.1.1:4022/udp/239.0.0.2:6000",
            LiveCatchupAndProtocol.rewriteMulticastWithUdpxy("udp://@239.0.0.2:6000", "192.168.1.1:4022"),
        )

        val extinf = """#EXTINF:-1 tvg-id="cctv1" catchup="append" catchup-source="?playseek=${'$'}{(b)yyyyMMddHHmmss}-${'$'}{(e)yyyyMMddHHmmss}" catchup-days="7",CCTV-1"""
        val spec = LiveCatchupAndProtocol.parseCatchupFromExtinf(extinf)
        assertTrue(spec.supported)
        assertEquals("append", spec.mode)
        assertEquals(7, spec.days)

        val utc = TimeZone.getTimeZone("UTC")
        val startMs = 1_700_000_000_000L // 2023-11-14 22:13:20 UTC
        val endMs = startMs + 3_600_000L
        val catchupUrl = LiveCatchupAndProtocol.buildCatchupUrl("https://tv.example.com/cctv1.m3u8", spec, startMs, endMs, utc)
        assertEquals("https://tv.example.com/cctv1.m3u8?playseek=20231114221320-20231114231320", catchupUrl)

        val flussonic = LiveCatchupAndProtocol.buildCatchupUrl(
            "https://tv.example.com/live/cctv1/index.m3u8",
            LiveCatchupAndProtocol.CatchupSpec(mode = "flussonic", days = 3),
            startMs,
            endMs,
            utc,
        )
        assertEquals("https://tv.example.com/live/cctv1/index-1700000000-3600.m3u8", flussonic)
    }

    @Test
    fun audioSyncControllerClampsAndComputesPcmBytes() {
        assertEquals(2000, AudioSyncController.setOffsetMs(5000))
        assertEquals(-2000, AudioSyncController.setOffsetMs(-4000))
        assertEquals(0, AudioSyncController.setOffsetMs(0))

        // 48000 Hz * 2 ch * 2 bytes/sample = 192000 bytes/sec => 50ms = 9600 bytes
        assertEquals(9600L, AudioSyncController.bytesForMs(50, 48_000, 2, 2))
        assertEquals(0L, AudioSyncController.bytesForMs(0, 48_000, 2, 2))
    }

    @Test
    fun danmakuParserParsesXmlAndJsonFormats() {
        val xml = """
            <i>
              <d p="12.5,1,25,16777215,1700000000,0,abc,1">前排打卡 &amp; 4K 清晰！</d>
              <d p="3.2,4,25,16711680,1700000001,0,def,2">底部红字</d>
            </i>
        """.trimIndent()
        val parsedXml = DanmakuParser.parseAuto(xml)
        assertEquals(2, parsedXml.size)
        assertEquals(3200L, parsedXml[0].timeMs)
        assertTrue(parsedXml[0].isSpecial)
        assertEquals("前排打卡 & 4K 清晰！", parsedXml[1].text)
        assertFalse(parsedXml[1].isSpecial)

        val dandanJson = JSONObject().put(
            "comments",
            JSONArray()
                .put(JSONObject().put("p", "18.0,1,16777215,0").put("m", "名场面来了"))
                .put(JSONObject().put("p", "5.5,5,65280,0").put("m", "顶部绿色")),
        ).toString()
        val parsedJson = DanmakuParser.parseAuto(dandanJson)
        assertEquals(2, parsedJson.size)
        assertEquals(5500L, parsedJson[0].timeMs)
        assertEquals("名场面来了", parsedJson[1].text)

        val iqiyiXml = """
            <danmu><data><entry><list>
              <bulletInfo><content>京海不大&#128064;怎么个事</content><showTime>12</showTime><color>ffffff</color><position>0</position></bulletInfo>
              <bulletInfo><content>梦开始的地方 &amp; 高能</content><showTime>3</showTime><color>ff6600</color><position>1</position></bulletInfo>
            </list></entry></data></danmu>
        """.trimIndent()
        val parsedIqiyi = DanmakuParser.parseAuto(iqiyiXml)
        assertEquals(2, parsedIqiyi.size)
        assertEquals(3000L, parsedIqiyi[0].timeMs)
        assertEquals("梦开始的地方 & 高能", parsedIqiyi[0].text)
        assertTrue(parsedIqiyi[0].isSpecial)
        assertEquals(12000L, parsedIqiyi[1].timeMs)
        assertEquals("京海不大\uD83D\uDC40怎么个事", parsedIqiyi[1].text)

        val tencentJson = JSONObject().put(
            "barrage_list",
            JSONArray()
                .put(JSONObject().put("time_offset", "15000").put("content", "一念永恒过来的").put("content_style", """{"color":"15DE8F","position":1}"""))
                .put(JSONObject().put("time_offset", "2000").put("content", "打卡").put("content_style", "")),
        ).toString()
        val parsedTencent = DanmakuParser.parseAuto(tencentJson)
        assertEquals(2, parsedTencent.size)
        assertEquals(2000L, parsedTencent[0].timeMs)
        assertEquals("打卡", parsedTencent[0].text)
        assertEquals(0x15DE8F, parsedTencent[1].colorRgb)

        assertEquals("老仙儿说的没毛病啊", DanmakuParser.cleanDanmakuText("老仙儿说的没毛病啊[捂脸][狗头]"))
        assertEquals("", DanmakuParser.cleanDanmakuText("[色][捂脸]"))

        // 同秒高密度 8 条弹幕在 4 条轨道下最多只放 4 条，且绝不同轨重叠；后续足够间隔后自动复用轨道
        val burst = (0 until 8).map { i -> DanmakuItem(10_000L, "高密度测试弹幕$i") } +
            DanmakuItem(14_000L, "间隔后复用轨道弹幕")
        val placed = layoutDanmakuLanes(
            items = burst,
            maxLanes = 4,
            boxWidthPx = 1920,
            charWidthPx = 48f,
            scrollWindowMs = 9_500L,
            filterSpecial = false,
        )
        val atTenSec = placed.filter { it.item.timeMs == 10_000L }
        assertEquals(4, atTenSec.size)
        assertEquals(setOf(0, 1, 2, 3), atTenSec.map { it.lane }.toSet())
        assertTrue(placed.any { it.item.timeMs == 14_000L })

        // 60fps 连续弹幕时钟：正常播放线性外推、轻微漂移柔性收敛、大幅跳转即时对齐、暂停定格
        val step1 = stepDanmakuClock(10_000.0, 16.666, 10_017L, playing = true, playbackSpeed = 1.0f)
        assertTrue(step1 in 10_016.0..10_018.0)
        val soft = stepDanmakuClock(10_000.0, 16.0, 10_116L, playing = true, playbackSpeed = 1.0f)
        assertTrue(soft > 10_016.0 && soft < 10_040.0)
        val snap = stepDanmakuClock(10_000.0, 16.0, 25_000L, playing = true, playbackSpeed = 1.0f)
        assertEquals(25_000.0, snap, 0.01)
        val paused = stepDanmakuClock(10_000.0, 16.0, 10_500L, playing = false, playbackSpeed = 1.0f)
        assertEquals(10_500.0, paused, 0.01)
    }

    @Test
    fun hdrAndDolbyVisionColorTransformRoutesByDisplayCapabilities() {
        assertEquals(5, parseDolbyVisionProfile("video/dolby-vision", "dvhe.05.09"))
        assertEquals(8, parseDolbyVisionProfile("video/dolby-vision", "dvh1.08.06"))
        assertEquals(7, parseDolbyVisionProfile("video/dolby-vision", "dvhe.07.06"))
        assertEquals(null, parseDolbyVisionProfile("video/hevc", "hev1.1.6.L150"))

        val sonyHdr10Only = DisplayHdrCapabilitiesInfo(supportsDolbyVision = false, supportsHdr10 = true, supportsHlg = true)
        val sdrOnlyTv = DisplayHdrCapabilitiesInfo(supportsDolbyVision = false, supportsHdr10 = false, supportsHlg = false)
        val dvTv = DisplayHdrCapabilitiesInfo(supportsDolbyVision = true, supportsHdr10 = true, supportsHlg = true)

        // Media3 C 常量值：COLOR_SPACE_BT2020 = 6, COLOR_TRANSFER_ST2084 = 6, COLOR_TRANSFER_HLG = 7
        val bt2020 = 6
        val pq = 6
        val hlg = 7

        // 非 DV 电视播 DV Profile 5 -> 自动激活 GPU IPT-PQ-C2 还原；支持 DV 的电视直通
        assertEquals(VideoColorTransform.DV_PROFILE5_TO_SDR, decideVideoColorTransform("video/dolby-vision", "dvhe.05.09", bt2020, pq, sonyHdr10Only, HdrColorMode.AUTO))
        assertEquals(VideoColorTransform.NONE, decideVideoColorTransform("video/dolby-vision", "dvhe.05.09", bt2020, pq, dvTv, HdrColorMode.AUTO))
        assertEquals(VideoColorTransform.NONE, decideVideoColorTransform("video/dolby-vision", "dvhe.05.09", bt2020, pq, sonyHdr10Only, HdrColorMode.PASSTHROUGH))

        // 支持 HDR10 的电视播 HDR10 直通；纯 SDR 电视播 HDR10/HLG 自动激活 GPU 色调映射；强制校正同样生效
        assertEquals(VideoColorTransform.NONE, decideVideoColorTransform("video/hevc", "hev1.2.4", bt2020, pq, sonyHdr10Only, HdrColorMode.AUTO))
        assertEquals(VideoColorTransform.HDR10_PQ_TO_SDR, decideVideoColorTransform("video/hevc", "hev1.2.4", bt2020, pq, sdrOnlyTv, HdrColorMode.AUTO))
        assertEquals(VideoColorTransform.HDR10_PQ_TO_SDR, decideVideoColorTransform("video/hevc", "hev1.2.4", bt2020, pq, sonyHdr10Only, HdrColorMode.FORCE_SDR))
        assertEquals(VideoColorTransform.HLG_TO_SDR, decideVideoColorTransform("video/hevc", "hev1.2.4", bt2020, hlg, sdrOnlyTv, HdrColorMode.AUTO))
    }

    @Test
    fun onlineSubtitleExtractorHandlesPlainGzipAndZip() {
        val srt = "1\n00:00:01,000 --> 00:00:03,000\n你好世界\n".toByteArray(Charsets.UTF_8)

        val (plainName, plainOut) = OnlineSubtitleRepository.extractSubtitleBytes("demo.srt", srt)
        assertEquals("demo.srt", plainName)
        assertEquals("你好世界", SubtitleFile.parse(plainName, plainOut).cues.first().text)

        val gzBytes = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { it.write(srt) }
            bos.toByteArray()
        }
        val (gzName, gzOut) = OnlineSubtitleRepository.extractSubtitleBytes("demo.srt.gz", gzBytes)
        assertEquals("demo.srt", gzName)
        assertEquals("你好世界", SubtitleFile.parse(gzName, gzOut).cues.first().text)

        val zipBytes = ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("movie.zh.srt"))
                zos.write(srt)
                zos.closeEntry()
            }
            bos.toByteArray()
        }
        val (zipName, zipOut) = OnlineSubtitleRepository.extractSubtitleBytes("bundle.zip", zipBytes)
        assertEquals("movie.zh.srt", zipName)
        assertEquals("你好世界", SubtitleFile.parse(zipName, zipOut).cues.first().text)
    }

    @Test
    fun migrationPrepareAcceptsSkipMemoriesAndBackwardCompatiblePayload() {
        val withSkip = JSONObject()
            .put("schemaVersion", 1)
            .put("favorites", JSONArray())
            .put("history", JSONArray())
            .put("searches", JSONArray())
            .put("playlists", JSONArray())
            .put("sources", JSONArray())
            .put(
                "skipMemories",
                JSONArray().put(
                    JSONObject()
                        .put("key", "三体")
                        .put("title", "三体")
                        .put("introMs", 90000)
                        .put("outroMs", 120000)
                        .put("enabled", true),
                ),
            )
            .toString()
        val prepared = Migration.prepare(withSkip)
        val skips = prepared.optJSONArray("skipMemories")
        assertNotNull(skips)
        assertEquals(1, skips!!.length())
        assertEquals(90000L, skips.getJSONObject(0).getLong("introMs"))
    }
}
