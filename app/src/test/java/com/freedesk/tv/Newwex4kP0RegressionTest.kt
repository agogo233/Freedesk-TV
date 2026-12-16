package com.freedesk.tv

import androidx.media3.common.PlaybackException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class Newwex4kP0RegressionTest {

    // T1: 通用保护壳预检摘要与新根包准入（修正 NativeLibraryInfo 完整签名）
    @Test
    fun t1_genericProtectedSummaryIncludesShaAbiGuardAndHitRate() {
        val inspection = RuntimeInspection(
            sha256 = "930246fdce1ab6b0cdcd2cd4871d941f02407e3709db723be6a656a4f455012c",
            bytes = 1_065_502,
            md5Checked = true,
            dexCount = 1,
            classCount = 110,
            siteClassFound = true,
            nativeAbis = listOf("armeabi-v7a", "arm64-v8a"),
            protectedPayload = true,
            nativeLibraries = listOf(
                NativeLibraryInfo(
                    entry = "assets/wexguard_v7.so",
                    abi = "armeabi-v7a",
                    sha256 = "0614b7b1".padEnd(64, '0'),
                    loadSegments = 2,
                    aligned16kb = false,
                ),
                NativeLibraryInfo(
                    entry = "assets/wexguard_v8.so",
                    abi = "arm64-v8a",
                    sha256 = "646f8bb4".padEnd(64, '0'),
                    loadSegments = 2,
                    aligned16kb = true,
                ),
            ),
            protectedPayloads = listOf(ProtectedPayloadInfo("assets/wexshinidie.guard", 1_001_686, "e4d560e1".padEnd(64, '0'))),
            hasInitClass = true,
        )
        assertTrue(inspection.genericProtectedDexExecutable)
        assertFalse(inspection.protectedDexExecutable)
        val summary = inspection.formatGenericProtectedSummary(siteHitCount = 86, siteTotalCount = 86)
        assertTrue(summary.contains("930246fdce1ab6b0"))
        assertTrue(summary.contains("MD5一致"))
        assertTrue(summary.contains("armeabi-v7a/arm64-v8a"))
        assertTrue(summary.contains("86/86"))
        assertTrue(inspection.summary.contains("930246fdce1ab6b0"))
    }

    // T2: 多画质候选阶梯排序、ResolvedPlayback 透传、回环代理去壳兜底与同集降档决策
    @Test
    fun t2_qualityLadderRanksPropagatesAndSelectsFallbackSafely() {
        val payload = JSONObject().put(
            "url",
            JSONArray(
                listOf(
                    "高清720P", "https://cdn.example.com/720.mp4",
                    "原画4K", "http://127.0.0.1:9978/kaiser?url=https%3A%2F%2Fpan.example.com%2F4k.mkv&ua=CustomUA",
                    "超清1080P", "https://cdn.example.com/1080.mp4",
                )
            )
        )
        val selected = normalizePlaybackUrlField(payload)
        assertTrue(selected.startsWith("http://127.0.0.1:9978/kaiser"))

        val candidates = extractPlaybackQualityCandidates(payload)
        assertEquals(4, candidates.size)
        assertEquals("原画4K", candidates[0].label)
        assertTrue(candidates[0].isLoopbackProxy)
        assertEquals("超清1080P", candidates[1].label)
        assertEquals("高清720P", candidates[2].label)
        assertTrue(candidates[3].fallbackOnly)
        assertEquals("https://pan.example.com/4k.mkv", candidates[3].url)
        assertEquals("CustomUA", candidates[3].headers["User-Agent"])

        // 验证 ResolvedPlayback.parse 保留 qualityCandidates
        val resolved = ResolvedPlayback.parse(payload.toString(), "https://example.com/")
        assertEquals(4, resolved.qualityCandidates.size)
        assertEquals("超清1080P", resolved.qualityCandidates[1].label)

        // 验证 4K 解码失败优先降档至 1080P，不激活 fallbackOnly
        val nextOnDecoder = selectNextQualityCandidate(
            candidates = resolved.qualityCandidates,
            currentIndex = 0,
            errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            httpStatus = null,
            unrecognizedContainer = false,
        )
        assertNotNull(nextOnDecoder)
        assertEquals(1, nextOnDecoder!!.first)
        assertEquals("超清1080P", nextOnDecoder.second.label)

        // 验证单回环代理候选仅在代理不可达时激活 fallbackOnly，解码失败绝不绕回直链
        val singleProxy = listOf(candidates[0], candidates[3])
        assertNull(
            selectNextQualityCandidate(
                candidates = singleProxy,
                currentIndex = 0,
                errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                httpStatus = null,
                unrecognizedContainer = false,
            )
        )
        val onProxyDown = selectNextQualityCandidate(
            candidates = singleProxy,
            currentIndex = 0,
            errorCode = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            httpStatus = null,
            unrecognizedContainer = false,
        )
        assertNotNull(onProxyDown)
        assertEquals(1, onProxyDown!!.first)
        assertTrue(onProxyDown.second.fallbackOnly)
    }

    // T3: 保护壳阶段枚举脱敏、R8 安全白名单与 PlaybackFailure 归因
    @Test
    fun t3_protectedInitFailureMessageOmitsUrlsAndSurvivesR8Whitelist() {
        val raw = RuntimeException("failed loading https://secret.example.com/token=abc123")
        val msg = formatProtectedInitFailure(ProtectedInitStage.INIT_INVOKE, raw)
        assertTrue(msg.contains("INIT_INVOKE"))
        assertTrue(msg.contains("RuntimeException"))
        assertFalse(msg.contains("secret.example.com"))
        assertFalse(msg.contains("abc123"))

        assertTrue(isSafeHostRuntimeMessage(msg))
        assertTrue(isSafeHostRuntimeMessage("保护壳二级加载器未建立[LOADER_CHECK]"))
        assertTrue(isSafeHostRuntimeMessage("Spider ABI 不匹配[CLASS_LOAD]"))
        assertTrue(isSafeHostRuntimeMessage("来源单次请求超时（已保护当前播放流），请重试"))

        val src = Source("s-4k", "玩偶4K", "csp_AiNewWoggGuard", 3).let {
            it.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = it.configDigest, runtimeApprovedAt = 100L)
        }
        val mapped = sourcePlaybackFailure(src, IllegalStateException("来源执行失败 · ProtectedInitException · player · $msg"))
        assertEquals(PlaybackFailureStage.SPIDER_INIT, mapped.stage)
        assertTrue(mapped.message!!.contains("INIT_INVOKE:RuntimeException"))
        assertFalse(mapped.message!!.contains("secret.example.com"))
    }

    // T4: 去壳直链 SSRF 与凭据安全校验，以及大小写不敏感 UA 保留
    @Test
    fun t4_unwrapLoopbackProxyRejectsUnsafeTargetsAndPreservesExistingUa() {
        val cases = listOf(
            "http://127.0.0.1:9978/kaiser?url=http%3A%2F%2Fuser%3Apass%40cdn.example.com%2Fa.mkv",
            "http://127.0.0.1:9978/kaiser?url=http%3A%2F%2F127.0.0.1%3A8080%2Fsecret",
            "http://127.0.0.1:9978/kaiser?url=http%3A%2F%2F192.168.1.1%2Fadmin",
            "http://127.0.0.1:9978/kaiser?url=file%3A%2F%2F%2Fetc%2Fpasswd",
        )
        cases.forEach { url ->
            assertNull("应当拒绝不安全目标: $url", unwrapLoopbackProxyFallback(url))
        }

        val withLowercaseUa = unwrapLoopbackProxyFallback(
            "http://127.0.0.1:28726/proxy?url=https%3A%2F%2Fpan.example.com%2F4k.mkv&ua=FallbackUA",
            baseHeaders = mapOf("user-agent" to "BaseUA/1.0"),
        )
        assertNotNull(withLowercaseUa)
        assertEquals("BaseUA/1.0", withLowercaseUa!!.headers["user-agent"])
        assertNull(withLowercaseUa.headers["User-Agent"])
    }

    // T5: SourceProxy 滑动租约续期、次选 proxy:// 复用同租约、过期严格返回 410（禁止免鉴权复活）
    @Test
    fun t5_sourceProxySlidingLeaseSecondaryProxyAndStrictExpiry() {
        val now = AtomicLong(1_000L)
        val hardStallCalled = AtomicBoolean(false)
        val source = Source("src-4k", "4K", "csp_Test", 3, origin = "https://example.com")
        val proxy = SourceProxy(
            invoke = { _, params ->
                val tag = params["q"].orEmpty().ifBlank { "main" }
                arrayOf<Any>(200, "video/mp4", ByteArrayInputStream(tag.toByteArray(Charsets.UTF_8)))
            },
            directInvoke = null,
            clock = { now.get() },
            leaseTtlMs = 120_000L,
            stallTimeoutMs = 30_000L,
            killGraceMs = 10_000L,
            onHardStall = { hardStallCalled.set(true) },
            preferredPorts = 49152..49200,
        )
        proxy.use {
            val rawMulti = JSONObject()
                .put("parse", 0)
                .put(
                    "url",
                    JSONArray(
                        listOf(
                            "原画", "http://127.0.0.1:${it.localPort}/proxy?do=test&q=4k",
                            "超清", "proxy://do=test&q=1080p",
                        )
                    )
                )
            val wrapped = JSONObject(it.wrap(source, rawMulti.toString()))
            val mainStreamUrl = wrapped.getString("url")
            val token = wrapped.getString("freedeskLease")
            val candidates = extractPlaybackQualityCandidates(wrapped)
            assertEquals(2, candidates.size)
            assertEquals(mainStreamUrl, candidates[0].url)
            assertTrue(candidates[1].url.startsWith("http://127.0.0.1:${it.localPort}/proxy/$token/"))

            // 推进 90s（仍在 120s 内），访问主流触发滑动续期
            now.addAndGet(90_000L)
            val conn1 = URL(mainStreamUrl).openConnection() as HttpURLConnection
            assertEquals(200, conn1.responseCode)
            assertEquals("4k", conn1.inputStream.readBytes().toString(Charsets.UTF_8))
            conn1.disconnect()

            // 再推进 90s（距初始创建已 180s，但因上一步滑动续期仍未过期），验证次选 proxy:// 复用同租约成功出流
            now.addAndGet(90_000L)
            val conn2 = URL(candidates[1].url).openConnection() as HttpURLConnection
            assertEquals(200, conn2.responseCode)
            assertEquals("1080p", conn2.inputStream.readBytes().toString(Charsets.UTF_8))
            conn2.disconnect()

            // 显式 release 后必须返回 410，禁止复活
            it.release(source, token)
            val conn3 = URL(mainStreamUrl).openConnection() as HttpURLConnection
            assertEquals(410, conn3.responseCode)
            conn3.disconnect()

            // 租约真正超时过期（超过 TTL 且未被 leaseKeep 续期）也必须严格返回 410，交由 PlaybackService 重新鉴权解析
            val wrapped2 = JSONObject(it.wrap(source, """{"parse":0,"url":"http://127.0.0.1:${it.localPort}/proxy?do=test&q=exp"}"""))
            val expUrl = wrapped2.getString("url")
            now.addAndGet(125_000L)
            val conn4 = URL(expUrl).openConnection() as HttpURLConnection
            assertEquals(410, conn4.responseCode)
            conn4.disconnect()
            assertFalse(hardStallCalled.get())
        }
    }

    // T7: CatalogParser 保留 vod_tag=action 并支持 Media JSON 往返
    @Test
    fun t7_catalogParserPreservesVodTagAction() {
        val src = Source("s-cfg", "配置┃中心", "csp_PanConfigGuard", 3, origin = "https://example.invalid/repo.json")
        val page = CatalogParser.json(
            """{"list":[{"vod_id":"quark_login","vod_name":"夸克扫码登录","vod_remarks":"未扫码","vod_tag":"action"}]}""",
            src,
        )
        assertEquals(1, page.media.size)
        assertEquals("action", page.media.first().vodTag)
        val roundTrip = Media.from(page.media.first().json())
        assertEquals("action", roundTrip.vodTag)
    }

    // T8: 网盘配置中心协议解析、网盘预选与来源识别
    @Test
    fun t8_panConfigStatusLoginAndProviderInference() {
        val st = parsePanConfigStatus(
            """{"quarkLoginText":"已配置","quarkCookie":true,"pan115LoginText":"未扫码","threadProxyMode":"go","threadProxyModeText":"Go多线程","goProxy":{"started":true,"statusText":"已启动","modeText":"Go SO库","architectureText":"armeabi-v7a"}}"""
        )
        assertTrue(st.providers["quark"]!!.configured)
        assertEquals("已配置", st.providers["quark"]!!.statusText)
        assertFalse(st.providers["pan115"]!!.configured)
        assertTrue(st.goProxy.started)
        assertEquals("Go多线程", st.threadProxyModeText)

        val start = parsePanLoginStart("""{"code":0,"taskId":"t-01","qrUrl":"https://pan.quark.cn/qr/1","msg":"请使用夸克扫码"}""")
        assertTrue(start.ok)
        assertEquals("t-01", start.taskId)

        val poll = parsePanLoginPoll("""{"status":"success","terminal":true,"msg":"登录成功"}""")
        assertEquals("success", poll.status)
        assertTrue(poll.terminal)

        assertEquals("quark", inferInitialPanProvider("夸克扫码登录"))
        assertEquals("pan115", inferInitialPanProvider("", lineName = "115原画4K"))
        assertEquals(PAN_TAB_PROXY, inferInitialPanProvider("多线程代理模式"))
        assertEquals(PAN_TAB_WEB, inferInitialPanProvider("网页版配置中心"))
        assertTrue(shouldAutoStartPanQr("夸克扫码登录"))
        assertFalse(shouldAutoStartPanQr("夸克 Cookie 清除"))

        val cfg = Source("s-cfg", "🐮配置┃中心🐮", "csp_PanConfigGuard", 3, origin = "https://example.invalid/repo.json", siteKey = "Wexconfig").let {
            it.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = it.configDigest, runtimeApprovedAt = 100L)
        }
        assertTrue(isPanConfigSource(cfg))
        assertEquals(cfg.id, findPanConfigSource(listOf(cfg), preferredOrigin = "https://example.invalid/repo.json")?.id)
    }

    // T9: Spider.action() 结果解析（配置中心地址 / 二维码 JSON / 纯文本）
    @Test
    fun t9_spiderActionOutcomeParsing() {
        val pan = parseSpiderActionOutcome("请打开 http://192.168.1.100:19988/config 完成设置")
        assertTrue(pan.openPanConfig)
        assertEquals("http://192.168.1.100:19988/config", pan.configUrl)

        val qr = parseSpiderActionOutcome("""{"title":"夸克扫码","qrcode":"https://pan.quark.cn/scan","msg":"请扫码"}""")
        assertEquals("夸克扫码", qr.qrTitle)
        assertEquals("https://pan.quark.cn/scan", qr.qrText)
    }

    // T10: GoProxy 回环代理断流（EOFException -> ERROR_CODE_IO_UNSPECIFIED）触发去壳直链兜底，但 403 不误绕过
    @Test
    fun t10_loopbackProxyIoDropActivatesDirectFallbackWhile403StaysBlocked() {
        val candidates = listOf(
            PlaybackQualityCandidate("原画4K", "http://127.0.0.1:25145/kaiser?url=https%3A%2F%2Fpan.example.com%2F4k.mkv", 100, isLoopbackProxy = true),
            PlaybackQualityCandidate("直链兜底", "https://pan.example.com/4k.mkv", -1, isLoopbackProxy = false, fallbackOnly = true),
        )
        val onEof = selectNextQualityCandidate(
            candidates = candidates,
            currentIndex = 0,
            errorCode = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            httpStatus = null,
            unrecognizedContainer = false,
        )
        assertNotNull(onEof)
        assertEquals(1, onEof!!.first)
        assertTrue(onEof.second.fallbackOnly)

        assertNull(
            selectNextQualityCandidate(
                candidates = candidates,
                currentIndex = 0,
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                httpStatus = 403,
                unrecognizedContainer = false,
            )
        )
    }
}
