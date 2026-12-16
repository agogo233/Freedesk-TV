package com.freedesk.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    @Test fun batchRemovalFocusMatchesOriginalOrderAndScansEachVisibleRowAtMostOnce() {
        fun media(id: String) = Media(id, "owned", id, id)
        fun expected(rows: List<Media>, selected: List<String>): String {
            val removed = rows.filter { it.id in selected }
            val start = rows.indexOfFirst { row -> removed.any { it.id == row.id } }.coerceAtLeast(0)
            val survivors = rows.filterNot { row -> removed.any { it.id == row.id } }
            return survivors.getOrNull(start.coerceAtMost(survivors.lastIndex))?.id.orEmpty()
        }
        val ids = listOf("b", "a", "c", "b", "d", "e", "a")
        for (visibleMask in 0 until (1 shl ids.size)) {
            val rows = ids.filterIndexed { i, _ -> visibleMask and (1 shl i) != 0 }.map(::media)
            for (selectedMask in 0 until 32) {
                val chosen = listOf("a", "c", "c", "d", "hidden").filterIndexed { i, _ -> selectedMask and (1 shl i) != 0 }
                assertEquals(expected(rows, chosen), libraryFocusAfterRemoval(rows, chosen.toSet()))
            }
        }
        val rows = List(3200) { media("large-$it") }
        val idsToRemove = rows.mapTo(HashSet()) { it.id }
        var probes = 0
        val counted = object : Set<String> by idsToRemove {
            override fun contains(element: String): Boolean { probes++; return element in idsToRemove }
        }
        assertEquals("", libraryFocusAfterRemoval(rows, counted))
        assertEquals(rows.size, probes)
        assertEquals(rows.last().id, libraryFocusAfterRemoval(rows, rows.dropLast(1).mapTo(HashSet()) { it.id }))
        assertEquals(rows.first().id, libraryFocusAfterRemoval(rows, rows.drop(1).mapTo(HashSet()) { it.id }))
    }

    @Test fun m3uEpgMirrorsAreIndividualValidatedUrlsRatherThanOneCombinedRequest() {
        assertEquals(listOf("https://one.example/epg.xml?a=1,2", "https://two.example/epg.xml.gz"),
            epgUrlCandidates("https://one.example/epg.xml?a=1,2, https://two.example/epg.xml.gz,https://two.example/epg.xml.gz"))
        assertTrue(epgUrlCandidates("", "https://source.example/list.m3u").isEmpty())
        assertEquals(listOf("https://source.example/guide.xml"), epgUrlCandidates("./guide.xml\nfile:///private", "https://source.example/list.m3u"))
    }

    @Test fun lemonStylePlaylistKeepsGroupIdentityAndExactSignedQuery() {
        val url = "https://media.example/index.m3u8?timestamp=20261024120000&token=fake%2Bvalue&empty=&x=1,2"
        val channels = CatalogParser.live("#EXTM3U\n#EXTINF:-1 tvg-id=\"CCTV1\" tvg-name=\"CCTV1\" tvg-logo=\"https://img.example/logo.webp\",group-title=\"央视专版\",CCTV1\n$url", "test", "https://source.example/list.m3u")
        assertEquals(1, channels.size)
        assertEquals("央视专版", channels.single().remark)
        assertEquals("CCTV1", channels.single().tvgId)
        assertEquals(url, channels.single().lines.single().episodes.single().url)
    }

    @Test fun currentFeimaoGz360ProfileBindsItsActualEntryAndDoesNotInheritAnotherSitesApproval() {
        val root = "6147c81ecbb15a9d77bc606f57382aa0d0434c3da255da8113350d25135c88c2"
        val source = Source("owned-feimao-guazi", "瓜子", "csp_Gz360", 3, siteKey = "csp_Gz360",
            spider = "https://img2.tofaka.com/autoupload/f/eja2s/20261018/jgAC/0X0/PandaQ261018.png")
        val inspection = RuntimeInspection(root, 1024, false, 1, 1, true, emptyList(), false, codeLoading = true,
            processExecution = true, nativeLoading = true, restrictedDexProfile = RestrictedDexProfiles.GZ360_CURRENT)
        RestrictedDexProfiles.validate(source, inspection)
        assertFalse(source.runtimeApproved)
        assertEquals(RestrictedDexProfiles.GZ360_CURRENT, RestrictedDexProfiles.identify(root, "com.github.catvod.spider.Gz360"))
        assertEquals("", RestrictedDexProfiles.identify("a".repeat(64), "com.github.catvod.spider.Gz360"))
        assertTrue(RestrictedDexProfiles.deniedClasses(RestrictedDexProfiles.GZ360_CURRENT).contains("com.github.catvod.spider.GoProxy"))
        assertFalse(inspection.copy(dexLoading = true).restrictedDexExecutable)
        for (changed in listOf(source.copy(siteKey = "csp_Jpys"), source.copy(url = "csp_Jpys"),
            source.copy(siteConfig = """{"ext":"https://example.org/new"}"""), source.copy(spider = "https://example.org/new.jar"))) {
            assertThrows(IllegalArgumentException::class.java) { RestrictedDexProfiles.validate(changed, inspection) }
        }
        val legacy = stableId(source.id, source.url, source.origin, source.configBase, source.spider, source.siteConfig, source.headers.toSortedMap().toString(), source.siteKey)
        assertNotEquals(legacy, source.configDigest)
        assertFalse(source.copy(runtimeSha256 = root, runtimeConfigDigest = legacy, runtimeApprovedAt = 1).runtimeApproved)
    }
    @Test fun repeatedFilterValuesKeepFirstLabelAndStillValidateEveryDeclaration() {
        val source = Source("owned-duplicate-filters", "自有筛选", "https://example.org/api", 4)
        val raw = """{"filters":{"1":[{"key":"sort","name":"排序","value":[{"n":"全部","v":""},{"n":"最热","v":"d_score"},{"n":"高分","v":"d_score"}]}]},"list":[]}"""
        val options = CatalogParser.json(raw, source).sourceFilters.getValue("1").single().options
        assertEquals(listOf(CatalogFilterOption("全部", ""), CatalogFilterOption("最热", "d_score")), options)
        // An empty label is legal (荐片 ships one); the value still identifies the option.
        assertEquals(listOf(CatalogFilterOption("全部", ""), CatalogFilterOption("最热", "d_score")),
            CatalogParser.json(raw.replace("高分", ""), source).sourceFilters.getValue("1").single().options)
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.json(raw.replace("高分", "x".repeat(129)), source) }
    }
    @Test fun emptyFilterLabelIsAcceptedButValueLimitStays() {
        // 荐片 ships one option with n="" and a real value; the value is what the dialog shows.
        val source = Source("owned-empty-filter-label", "自有筛选", "https://example.org/api", 4)
        val raw = """{"filters":{"1":[{"key":"area","name":"地区","value":[{"n":"","v":"大陆"},{"n":"港台","v":"2"}]}]},"list":[]}"""
        val options = CatalogParser.json(raw, source).sourceFilters.getValue("1").single().options
        assertEquals(listOf(CatalogFilterOption("", "大陆"), CatalogFilterOption("港台", "2")), options)
        val long = "x".repeat(1025)
        assertThrows(IllegalArgumentException::class.java) {
            CatalogParser.json(raw.replace("\"大陆\"", "\"" + long + "\""), source)
        }
    }
    @Test fun eggpInitializationRequiresRecordedRootAndEntryAndDoesNotApproveOtherSites() {
        val source = Source("owned-eggp-profile", "瓜子", "csp_Gz360", 3, siteKey = "瓜子影视", spider = EggpDexProfile.RUNTIME_URL)
        val inspection = RuntimeInspection(EggpDexProfile.ROOT_SHA, 1024, false, 1, 1, true, emptyList(), false,
            codeLoading = true, processExecution = true, dexLoading = true, eggpDexProfile = EggpDexProfile.ID)
        assertTrue(inspection.eggpDexExecutable)
        EggpDexProfile.validate(source, inspection)
        assertFalse(source.runtimeApproved)
        val legacy = stableId(source.id, source.url, source.origin, source.configBase, source.spider, source.siteConfig, source.headers.toSortedMap().toString(), source.siteKey)
        assertNotEquals(legacy, source.configDigest)
        assertFalse(source.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = legacy, runtimeApprovedAt = 1).runtimeApproved)
        assertEquals("", EggpDexProfile.identify("0".repeat(64), "com.github.catvod.spider.Gz360"))
        assertEquals("", EggpDexProfile.identify(inspection.sha256, "com.github.catvod.spider.UnknownEntry"))
        assertFalse(inspection.copy(sha256 = "0".repeat(64)).eggpDexExecutable)
        assertFalse(inspection.copy(nativeLoading = true).eggpDexExecutable)
        assertFalse(inspection.copy(protectedPayload = true).eggpDexExecutable)
        assertThrows(IllegalArgumentException::class.java) { EggpDexProfile.validate(source.copy(siteKey = "独播影视"), inspection) }
        assertThrows(IllegalArgumentException::class.java) { EggpDexProfile.validate(source.copy(spider = "https://example.org/changed.jar"), inspection) }
        assertThrows(IllegalArgumentException::class.java) { EggpDexProfile.validate(source.copy(url = "csp_Duboku"), inspection) }
    }
    @Test fun eggpPackageContractBindsDeclaredPairsAndPreservesExistingGuaziApprovalPolicy() {
        val source = Source("owned-eggp-ikan", "爱看", "csp_Ikanbot", 3, siteKey = "爱看机器人", spider = EggpDexProfile.RUNTIME_URL)
        val inspection = RuntimeInspection(EggpDexProfile.ROOT_SHA, 1024, false, 1, 1, true, emptyList(), false,
            codeLoading = true, processExecution = true, dexLoading = true, eggpDexProfile = EggpDexProfile.PACKAGE)
        EggpDexProfile.validate(source, inspection)
        assertFalse(source.runtimeApproved)
        assertEquals(EggpDexProfile.PACKAGE, EggpDexProfile.identify(inspection.sha256, "com.github.catvod.spider.Ikanbot"))
        assertEquals("", EggpDexProfile.identify(inspection.sha256, "com.github.catvod.spider.Init"))
        for (changed in listOf(source.copy(siteKey = "瓜子影视"), source.copy(url = "csp_Gz360"), source.copy(spider = "https://example.org/replacement.jar"))) {
            assertThrows(IllegalArgumentException::class.java) { EggpDexProfile.validate(changed, inspection) }
        }
        assertThrows(IllegalArgumentException::class.java) { EggpDexProfile.validate(source, inspection.copy(sha256 = "f".repeat(64))) }
        val guazi = source.copy(url = "csp_Gz360", siteKey = "瓜子影视")
        val legacy = stableId(guazi.id, guazi.url, guazi.origin, guazi.configBase, guazi.spider, guazi.siteConfig, guazi.headers.toSortedMap().toString(), guazi.siteKey)
        assertEquals(stableId(legacy, EggpDexProfile.ID), guazi.configDigest)
        assertEquals(EggpDexProfile.ID, EggpDexProfile.policyTag(guazi))
    }
    @Test fun currentJpysProfileBindsItsOwnRootAndDoesNotInheritOldApproval() {
        val root = "6147c81ecbb15a9d77bc606f57382aa0d0434c3da255da8113350d25135c88c2"
        val source = Source("owned-current-profile", "金牌", "csp_Jpys", 3, siteKey = "csp_Jpys",
            spider = "https://img2.tofaka.com/autoupload/f/eja2s/20261018/jgAC/0X0/PandaQ261018.png;md5;${"0".repeat(32)}",
            siteConfig = """{"ext":"https://y2s52n7.com"}""")
        val inspection = RuntimeInspection(root, 1024, false, 1, 1, true, emptyList(), false, codeLoading = true,
            processExecution = true, nativeLoading = true, restrictedDexProfile = RestrictedDexProfiles.JPYS_CURRENT)
        RestrictedDexProfiles.validate(source, inspection)
        assertEquals(RestrictedDexProfiles.JPYS_CURRENT, RestrictedDexProfiles.identify(root, "com.github.catvod.spider.Jpys"))
        assertTrue(RestrictedDexProfiles.deniedClasses(RestrictedDexProfiles.JPYS_CURRENT).contains("com.github.catvod.spider.GoProxy"))
        assertThrows(IllegalArgumentException::class.java) { RestrictedDexProfiles.validate(source, inspection.copy(sha256 = "b169ae61cf618e7637b0687f91e594796546dc2903a6c921eed7404bdfa33007")) }
        assertThrows(IllegalArgumentException::class.java) { RestrictedDexProfiles.validate(source.copy(spider = "https://example.org/other.jar"), inspection) }
        assertThrows(IllegalArgumentException::class.java) { RestrictedDexProfiles.validate(source.copy(siteKey = "csp_Gz360", url = "csp_Gz360"), inspection) }
        assertFalse(source.runtimeApproved)
    }
    @Test fun programmeRefreshUsesBusinessIdentityAndNearestTimeAndDate() {
        val zone = java.time.ZoneId.of("UTC"); val day = java.time.LocalDate.of(2026, 10, 18)
        fun stamp(date: java.time.LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val old = Programme("one", "原节目", stamp(day) + 60000, stamp(day) + 120000, "旧简介")
        val current = old.copy(title = "当前节目", start = stamp(day), end = stamp(day) + 120000)
        val changed = old.copy(description = "更新简介", end = old.end + 30000)
        assertEquals(1, programmeFocusIndex(listOf(current, changed), old, old.start))
        val near = old.copy(title = "新邻近节目", start = old.start + 1000)
        assertEquals(1, programmeFocusIndex(listOf(current, near), old, old.start))
        assertEquals(0, programmeFocusIndex(emptyList(), old, old.start))
        val dates = listOf(current, old.copy(start = stamp(day.plusDays(6)), end = 0))
        val index = ProgrammeCalendarIndex(dates, zone)
        assertEquals(day.plusDays(6), index.calendar(stamp(day), day.plusDays(5)).day)
        assertEquals(day, index.calendar(stamp(day), day.plusDays(3)).day)
    }
    @Test fun programmeDatesKeepEveryRowAndUseLocalDatesAcrossMidnightAndDst() {
        val zone = java.time.ZoneId.of("America/New_York")
        fun time(raw: String) = java.time.Instant.parse(raw).toEpochMilli()
        val overnight = Programme("one", "跨日", time("2026-11-01T03:30:00Z"), time("2026-11-01T06:30:00Z"))
        val repeated = listOf(overnight, Programme("one", "夏令时一点半", time("2026-11-01T05:30:00Z"), time("2026-11-01T06:00:00Z")),
            Programme("one", "标准时一点半", time("2026-11-01T06:30:00Z"), time("2026-11-01T07:00:00Z")))
        val day = java.time.LocalDate.of(2026, 11, 1)
        val index = ProgrammeCalendarIndex(repeated, zone)
        assertTrue(index.matches(repeated, zone))
        assertFalse(index.matches(repeated.toMutableList(), zone))
        assertFalse(index.matches(repeated, java.time.ZoneOffset.UTC))
        val current = index.calendar(time("2026-11-01T04:30:00Z"), null)
        assertEquals(day.minusDays(1), current.day); assertEquals(listOf(overnight), current.rows)
        val chosen = index.calendar(time("2026-11-01T04:30:00Z"), day)
        val afterClockUpdate = index.calendar(time("2026-11-01T06:01:00Z"), day)
        assertSame(chosen.days, afterClockUpdate.days)
        assertSame(chosen.rows, afterClockUpdate.rows)
        assertEquals(2, chosen.rows.size); assertEquals("11-01 01:30", programmeTime(chosen.rows[0].start, zone)); assertEquals("11-01 01:30", programmeTime(chosen.rows[1].start, zone))
        assertNotEquals(chosen.rows[0].start, chosen.rows[1].start)
        assertTrue(programmeTime(chosen.rows[0].start, zone, showOffset = true).endsWith("-04:00"))
        assertTrue(programmeTime(chosen.rows[1].start, zone, showOffset = true).endsWith("-05:00"))
        val rows = (1..120).map { Programme("one", "节目$it", time("2026-11-01T12:00:00Z") + it * 60000L, 0) }
        val largeIndex = ProgrammeCalendarIndex(rows, zone)
        assertEquals(120, largeIndex.calendar(time("2026-11-01T12:00:00Z"), day).rows.size)
        assertEquals(day, largeIndex.calendar(0, day.plusDays(5)).day)
        val empty = ProgrammeCalendarIndex(emptyList(), zone).calendar(0, day)
        assertTrue(empty.rows.isEmpty())
        assertNull(empty.day)
        assertEquals("11-01 20:01", programmeTime(rows.first().start, java.time.ZoneId.of("Asia/Shanghai")))
    }
    @Test fun playbackChildHeaderScopeUsesOriginAndRejectsDowngradeAndForeignPost() {
        val headers = mapOf("Authorization" to "owned", "Cookie" to "owned=1", "X-Private" to "owned", "Range" to "bytes=4-", "Referer" to "https://example.org/")
        assertEquals(headers, SourceHttpRedirects.scopedHeaders("https://example.org/a", "https://example.org/b", headers))
        assertEquals(setOf("Range", "Referer"), SourceHttpRedirects.scopedHeaders("https://example.org/a", "https://example.net/b", headers).keys)
        assertThrows(IllegalArgumentException::class.java) { SourceHttpRedirects.scopedHeaders("https://example.org/a", "http://example.org/b", headers) }
        assertThrows(IllegalArgumentException::class.java) { SourceHttpRedirects.scopedHeaders("https://example.org/a", "https://example.net/b", headers, "POST") }
    }
    @Test fun restrictedJpysProfileBindsRootEntryConfigurationAndPolicyRevision() {
        val root = "b169ae61cf618e7637b0687f91e594796546dc2903a6c921eed7404bdfa33007"
        val source = Source("jpys-owned-policy-test", "金牌", "csp_Jpys", 3, siteKey = "csp_Jpys",
            spider = "https://img2.tofaka.com/autoupload/f/eja2s/20261016/MmQe/0X0/PandaQ1016.png",
            siteConfig = """{"ext":"https://y2s52n7.com"}""")
        val profile = RestrictedDexProfiles.identify(root, RuntimeReference.from(source).className)
        assertEquals(RestrictedDexProfiles.JPYS, profile)
        assertEquals("", RestrictedDexProfiles.identify("a".repeat(64), RuntimeReference.from(source).className))
        assertEquals("", RestrictedDexProfiles.identify(root, "com.github.catvod.spider.Gz360"))
        val inspection = RuntimeInspection(root, 1024, false, 1, 1, true, emptyList(), false,
            codeLoading = true, processExecution = true, nativeLoading = true, restrictedDexProfile = profile)
        RestrictedDexProfiles.validate(source, inspection); assertTrue(inspection.restrictedDexExecutable)
        for (changed in listOf(source.copy(siteKey = "other"), source.copy(url = "csp_Gz360"),
            source.copy(siteConfig = """{"ext":"https://other.example"}"""), source.copy(spider = "https://other.example/jar"))) {
            assertFalse(RestrictedDexProfiles.matchesSource(changed))
            assertThrows(IllegalArgumentException::class.java) { RestrictedDexProfiles.validate(changed, inspection) }
        }
        assertThrows(IllegalArgumentException::class.java) { RestrictedDexProfiles.validate(source, inspection.copy(sha256 = "a".repeat(64))) }
        assertFalse(inspection.copy(dexLoading = true).restrictedDexExecutable)
        assertFalse(inspection.copy(protectedPayload = true).restrictedDexExecutable)
        val legacy = stableId(source.id, source.url, source.origin, source.configBase, source.spider, source.siteConfig, source.headers.toSortedMap().toString(), source.siteKey)
        assertNotEquals(legacy, source.configDigest)
        assertFalse(source.copy(runtimeSha256 = root, runtimeConfigDigest = legacy, runtimeApprovedAt = 1).runtimeApproved)
    }
    @Test fun nativeLoadReferencesWithoutPackagedLibrariesAreNotPlainDexAndDexLoadingCannotUseNativeProfile() {
        val external = RuntimeInspection("a".repeat(64), 1024, false, 1, 1, true, emptyList(), false, nativeLoading = true)
        assertTrue(external.unpackagedNativeLoading); assertFalse(external.plainExecutable); assertFalse(external.executable)
        assertTrue(external.summary.contains("包内未提供原生库"))
        val native = external.copy(nativeAbis = listOf("arm64-v8a"),
            nativeLibraries = listOf(NativeLibraryInfo("lib/arm64-v8a/libowned.so", "arm64-v8a", "b".repeat(64), 1, true)),
            nativeExecutionProfile = "owned-native-v1")
        assertFalse(native.unpackagedNativeLoading); assertTrue(native.nativeExecutable)
        assertFalse(native.copy(dexLoading = true).nativeExecutable)
        assertFalse(native.copy(processExecution = true).nativeExecutable)
        assertFalse(external.copy(nativeLoading = false, dexLoading = true).plainExecutable)
    }
    @Test fun internationalDomainsNormalizeBeforeImportResolutionAndOriginChecks() {
        assertEquals("http://xn--z7x900a.net/tv", CatalogParser.httpUrl("http://肥猫.net/tv"))
        assertEquals("https://xn--z7x900a.net/%E4%B8%AD%E6%96%87?q=%E7%94%B2", CatalogParser.httpUrl("https://肥猫.net/中文?q=甲"))
        assertEquals("https://xn--z7x900a.net/api", CatalogParser.httpUrl("../api", "https://肥猫.net/config/tv"))
        assertTrue(SourceHttpRedirects.sameOrigin("https://肥猫.net/a", "https://xn--z7x900a.net:443/b"))
        assertFalse(SourceHttpRedirects.sameOrigin("https://肥猫.net/a", "https://example.org/b"))
        val headers = mapOf("Cookie" to "owned", "User-Agent" to "Owned")
        assertEquals(headers, SourceHttpRedirects.follow("https://xn--z7x900a.net/a", "https://肥猫.net/b", 302, headers).headers)
        assertEquals(mapOf("User-Agent" to "Owned"), SourceHttpRedirects.follow("https://肥猫.net/a", "https://example.org/b", 302, headers).headers)
        for (url in listOf("https://user:pass@肥猫.net/a", "https://@肥猫.net/a", "https://肥猫.net:bad/a", "https://肥猫.net:99999/a", "file://肥猫.net/a", "https://肥猫.net\\evil/a")) {
            assertTrue(url, runCatching { CatalogParser.httpUrl(url) }.isFailure)
        }
        val source = CatalogParser.import("""{"spider":"../包.jar","sites":[{"key":"owned","type":3,"api":"脚本.js"}]}""", "https://肥猫.net/config/tv").sources.single()
        assertEquals("https://xn--z7x900a.net/config/%E8%84%9A%E6%9C%AC.js", source.url)
        assertEquals(source.url, RuntimeReference.from(source).url)
    }
    @Test fun jsApiSelectsScriptInsteadOfJarAndBindsOldApprovalToChangedSemantics() {
        val source = Source("js-api", "JS", "https://example.org/scripts/owned.JS?token=Aa", 3,
            origin = "https://example.org/config/tv.json", spider = "../host.jar;md5;" + "0".repeat(32))
        val ref = RuntimeReference.from(source)
        assertEquals(Profile.JS, ref.profile); assertEquals(source.url, ref.url); assertEquals("", ref.md5)
        assertEquals(source.url, RuntimeReference.from(source.copy(spider = "")).url)
        val same = source.copy(spider = source.url + ";md5;" + "A".repeat(32))
        assertEquals("a".repeat(32), RuntimeReference.from(same).md5)
        fun legacy(s: Source) = stableId(s.id, s.url, s.origin, s.configBase, s.spider, s.siteConfig, s.headers.toSortedMap().toString(), s.siteKey)
        assertNotEquals(legacy(source), source.configDigest)
        assertFalse(source.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = legacy(source), runtimeApprovedAt = 1).runtimeApproved)
        assertEquals(legacy(same), same.configDigest)
        assertFalse(source.copy(url = "https://example.org/api?file=wrong.js").isJsApi())
        assertEquals(Profile.DEX, RuntimeReference.from(source.copy(url = "csp_Owned")).profile)
    }
    @Test fun sourceRedirectsBindSchemeHostAndEffectivePortAndDoNotReplayPrivatePostBodies() {
        val headers = mapOf("Cookie" to "owned-cookie", "Authorization" to "owned-auth", "X-Api-Key" to "owned-key",
            "User-Agent" to "Owned", "Content-Type" to "text/plain")
        assertTrue(SourceHttpRedirects.sameOrigin("https://EXAMPLE.org/a", "https://example.org:443/b"))
        assertFalse(SourceHttpRedirects.sameOrigin("https://example.org:80/a", "http://example.org:80/b"))
        assertFalse(SourceHttpRedirects.sameOrigin("http://example.org:80/a", "http://example.org:81/b"))
        assertEquals(headers, SourceHttpRedirects.follow("https://example.org/a", "/b", 307, headers, "POST").headers)
        assertEquals("POST", SourceHttpRedirects.follow("https://example.org/a", "/b", 308, headers, "POST").method)
        val next = SourceHttpRedirects.follow("https://example.org/a", "https://other.example/b", 303, headers, "POST")
        assertEquals("GET", next.method)
        assertEquals(mapOf("User-Agent" to "Owned"), next.headers)
        assertTrue(runCatching { SourceHttpRedirects.follow("https://example.org/a", "https://other.example/b", 307, headers, "POST") }.isFailure)
        assertTrue(runCatching { SourceHttpRedirects.follow("https://example.org:80/a", "http://example.org:80/b", 302, headers) }.isFailure)
        assertEquals(mapOf("User-Agent" to "Owned"), SourceHttpRedirects.follow("https://example.org/a", "https://other.example/b", 302, headers).headers)
        assertTrue(runCatching { SourceHttpRedirects.follow("https://example.org/a", "/b", 305, headers) }.isFailure)
        assertTrue(runCatching { SourceHttpRedirects.follow("https://example.org/a", "", 302, headers) }.isFailure)
    }

    @Test fun cueMultipleFilesValidateBoundariesIdentityPathsAndLyricTimeBases() {
        val cue = """
            TITLE "自有专辑"
            PERFORMER "自有艺人"
            FILE "一.wav" WAVE
              TRACK 01 AUDIO
                TITLE "第一曲"
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "第二曲"
                INDEX 01 00:02:15
            FILE "子目录/二.wav" WAVE
              TRACK 03 AUDIO
                TITLE "最后一曲"
                INDEX 01 00:01:00
        """.trimIndent()
        val sheet = CueParser.parse(cue.toByteArray())
        val files = mapOf("一.wav" to Media("one", "s", "one", "整轨一", domain = "music", durationMs = 5000),
            "子目录/二.wav" to Media("two", "s", "two", "整轨二", domain = "music", durationMs = 4000))
        val songs = sheet.media("owned-cue", files)
        assertEquals(listOf(2200L, 2800L, 3000L), songs.map { it.durationMs })
        assertEquals(3, songs.map { it.id }.distinct().size)
        assertEquals(songs.map { it.id }, CueParser.parse(cue.replace("第一曲", "改名").toByteArray()).media("owned-cue", files).map { it.id })
        val changed = CueParser.parse(cue.replace("00:02:15", "00:02:30").toByteArray()).media("owned-cue", files)
        assertNotEquals(songs[0].id, changed[0].id); assertNotEquals(songs[1].id, changed[1].id); assertEquals(songs[2].id, changed[2].id)
        assertEquals(songs[1], Media.from(songs[1].json()))
        assertTrue(runCatching { Media.from(songs[1].json().put("segment", "damaged")) }.isFailure)
        assertTrue(runCatching { Media.from(songs[1].json().put("segment", songs[1].segment!!.json().put("endMs", 1))) }.isFailure)
        assertEquals("音频/一.wav", CueParser.resolvePath("目录/专辑.cue", "../音频/一.wav"))
        assertEquals("目录/音频/一.wav", CueParser.resolvePath("目录/专辑.cue", "音频\\一.wav"))
        for (path in listOf("../../外部.wav", "/绝对.wav", "C:\\绝对.wav", "https://example.org/audio.wav", "\\\\host\\share\\audio.wav"))
            assertThrows(IllegalArgumentException::class.java) { CueParser.resolvePath("目录/专辑.cue", path) }
        for (bad in listOf(cue.replace("00:02:15", "00:00:00"), cue.replace("00:02:15", "00:02:75"), cue.replace("00:01:00", "00:60:00"), cue.replace("INDEX 01 00:00:00", "")))
            assertTrue(runCatching { CueParser.parse(bad.toByteArray()) }.isFailure)
        assertTrue(runCatching { sheet.media("owned-cue", files.mapValues { it.value.copy(durationMs = 1000) }) }.isFailure)
        assertTrue(runCatching { sheet.media("owned-cue", files.mapValues { it.value.copy(durationMs = 0) }) }.isFailure)
        assertEquals(2500L, musicLyricPosition(300, songs[1].segment, "file"))
        assertEquals(300L, musicLyricPosition(300, songs[1].segment, "track"))
        val lyrics = LyricsParser.parse("[00:02.50]整轨第二曲歌词".toByteArray())
        assertEquals(0, lyrics.active(musicLyricPosition(300, songs[1].segment, "file"), 0))
        assertEquals(-1, lyrics.active(musicLyricPosition(300, songs[1].segment, "track"), 0))
    }
    @Test fun musicMetadataSurvivesMediaStorageWithoutChangingTrackIdentity() {
        val original = Media("stable", "location", "album/song.flac", "真实标题", summary = "真实歌手", remark = "真实专辑", domain = "music",
            locationPath = "album/song.flac", artist = "真实歌手", album = "真实专辑", albumArtist = "专辑艺人", durationMs = 183456,
            discNumber = 2, trackNumber = 7, year = 2024, format = "FLAC")
        assertEquals(original, Media.from(original.json()))
        assertEquals("stable", Media.from(original.json()).id)
        assertEquals(183456, Media.from(original.json()).durationMs)
    }
    @Test fun musicLocationsNamespaceTracksAndRebindRelativePathsWithoutChangingIdentity() {
        val first = MusicLocation("owned-one", "smb", "同名", "smb://host/share/音乐")
        val second = MusicLocation("owned-two", "smb", "同名", first.root)
        val url = "smb://host/share/%E9%9F%B3%E4%B9%90/%E4%B8%AD%E6%96%87/%E6%AD%8C%20%E6%9B%B2%25.wav"
        val media = first.media(url, "歌 曲%.wav")
        assertNotEquals(media.id, second.media(url, "歌 曲%.wav").id)
        assertEquals("中文/歌 曲%.wav", media.remoteId)
        val rebound = first.copy(root = "smb://newhost/newshare/新版")
        val mapped = rebound.resolve(media.remoteId)
        assertEquals(media.id, rebound.media(mapped, "歌 曲%.wav").id)
        assertEquals("中文/歌 曲%.wav", rebound.relative(mapped))
        assertEquals(media.id, first.copy(name = "已重命名").media(url, "歌 曲%.wav").id)
        assertEquals(stableId(url), MusicLocation("nas", "smb", "默认", first.root).media(url, "歌 曲%.wav").id)
        val dav = MusicLocation("dav-one", "webdav", "DAV", "https://example.org/dav/音乐/")
        val davUrl = dav.resolve("专辑/歌 曲%.wav")
        assertEquals("专辑/歌 曲%.wav", dav.relative(davUrl))
        assertEquals("", dav.directory("webdav+https://example.org/dav/音乐/"))
        assertEquals("专辑", dav.directory("webdav+https://example.org/dav/音乐/专辑/"))
        assertThrows(IllegalArgumentException::class.java) { dav.directory("webdav+https://elsewhere.org/dav/音乐/") }
        assertThrows(IllegalArgumentException::class.java) { dav.resolve("../secret.wav") }
        assertThrows(IllegalArgumentException::class.java) { first.relative("smb://host/share/音乐-other/song.wav") }
    }
    @Test fun webdavKeepsPathsInsideAuthorizedRootAndCredentialsOutsideUrls() {
        val root = WebDav.location("https://example.org/dav/%E9%9F%B3%E4%B9%90/")
        val child = WebDav.location("https://example.org/dav/%E9%9F%B3%E4%B9%90/%E6%AD%8C%20%E6%9B%B2%25.wav")
        assertTrue(WebDav.contains(root, child))
        assertEquals(child, WebDav.httpUrl(WebDav.mediaUrl(child)))
        assertTrue(isMusicPlaybackUrl(WebDav.mediaUrl(child)))
        assertTrue(isMusicPlaybackUrl("smb://server/share/song.wav"))
        assertFalse(isMusicPlaybackUrl("file:///private/song.wav"))
        assertFalse(isMusicPlaybackUrl("webdav+https://u:p@example.org/private/song.wav"))
        assertFalse(WebDav.contains(root, WebDav.location("https://example.org/dav/%E9%9F%B3%E4%B9%90-other/song.wav")))
        assertFalse(WebDav.contains(root, WebDav.location("https://elsewhere.org/dav/%E9%9F%B3%E4%B9%90/song.wav")))
        for (uri in listOf("https://u:p@example.org/dav/", "https://example.org/dav/../private/", "https://example.org/dav/%2e%2e/", "https://example.org/dav/%2fprivate", "https://example.org/dav/?password=x"))
            assertThrows(IllegalArgumentException::class.java) { WebDav.location(uri) }
    }
    @Test fun proxyHlsRewritesNestedPlaylistsKeysMapsAndSegmentsWithoutChangingOtherAttributes() {
        val seen = mutableListOf<String>()
        val text = "\uFEFF#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,URI=\"audio.m3u8\",NAME=\"音乐\"\n#EXT-X-KEY:METHOD=AES-128,URI=\"/proxy?id=key\",IV=0x01\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXT-X-STREAM-INF:BANDWIDTH=32000\nchild/list.m3u8\n#EXTINF:1,\nsegment.aac\n"
        val result = ProxyPlaylist.rewrite(text) { seen.add(it); "local/${seen.size}" }
        assertEquals(listOf("audio.m3u8", "/proxy?id=key", "init.mp4", "child/list.m3u8", "segment.aac"), seen)
        assertTrue(result.contains("METHOD=AES-128,URI=\"local/2\",IV=0x01"))
        assertTrue(result.contains("NAME=\"音乐\"")); assertTrue(result.contains("\nlocal/5\n"))
        assertThrows(IllegalArgumentException::class.java) { ProxyPlaylist.rewrite("<html>error</html>") { it } }
        for (mime in listOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl", "application/x-mpegURL")) {
            assertEquals("application/x-mpegURL", ResolvedPlayback.parse(org.json.JSONObject().put("url", "https://example.org/token").put("mime", mime).toString(), "https://example.org/").mime)
        }
    }
    @Test fun remoteProfilesKeepOpaqueEpisodeIdsAndSeparateHomeCategoryAndPlayerContracts() {
        val source = Source("t4", "远程", "https://example.org/api?token=keep&ac=old", 4, siteConfig = """{"ext":{"key":"value"}}""")
        assertEquals(setOf("extend", "filter"), RemoteSource.parameters(source).keys)
        val category = RemoteSource.parameters(source, category = "电影", page = 2, filters = mapOf("year" to "2026"))
        assertEquals("2", category["pg"])
        assertEquals("{\"year\":\"2026\"}", String(java.util.Base64.getDecoder().decode(category["ext"])))
        val play = RemoteSource.parameters(source, play = "opaque+id/2?key=a&b", flag = "线路")
        assertEquals("opaque+id/2?key=a&b", play["play"])
        val uri = RemoteSource.url(source.url, play)
        assertTrue(uri.contains("token=keep")); assertTrue(uri.contains("play=opaque%2Bid%2F2%3Fkey%3Da%26b"))
        assertFalse(RemoteSource.post(source))
        assertTrue(RemoteSource.post(source.copy(siteConfig = """{"freedeskProfile":"catvod-post-v1"}""")))
        val result = ResolvedPlayback.parse("""{"parse":0,"url":"./video.m3u8","header":"{\"Referer\":\"https://example.org/\"}","mime":"application/x-mpegURL"}""", "https://example.org/media/resolve")
        assertEquals("https://example.org/media/video.m3u8", result.url)
        assertEquals("https://example.org/", result.headers["Referer"])
        assertThrows(IllegalArgumentException::class.java) { ResolvedPlayback.parse("""{"parse":1,"url":"https://example.org/web"}""", source.url) }
        assertThrows(IllegalArgumentException::class.java) { ResolvedPlayback.parse("""{"url":"file:///etc/passwd"}""", source.url) }
    }
    @Test fun redirectedConfigResolvesAssetsWithoutChangingOriginAndKeepsLiveHeaders() {
        val origin = "https://example.org/config"
        val base = "https://cdn.example.org/folder/tv.json"
        val result = CatalogParser.import("""{"spider":"./spider.jar","sites":[{"key":"test","type":3,"api":"csp_Test"}],"lives":[{"name":"直播","url":"./list.m3u","epg":"./epg.xml","ua":"TV-UA","header":{"Referer":"https://example.org/"}}]}""", origin, base)
        val dynamic = result.sources.first()
        assertEquals(origin, dynamic.origin)
        assertEquals(base, Source.from(dynamic.json()).configBase)
        assertEquals("https://cdn.example.org/folder/spider.jar", RuntimeReference.from(dynamic).url)
        val live = result.sources.last()
        assertEquals("https://cdn.example.org/folder/list.m3u", live.url)
        assertEquals("https://cdn.example.org/folder/epg.xml", live.epgUrl)
        assertEquals("TV-UA", live.headers["User-Agent"])
        assertEquals("https://example.org/", live.headers["Referer"])
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.requestHeaders(org.json.JSONObject().put("ua", "a\r\nb")) }
    }
    @Test fun musicFormatRecognitionSeparatesNamesFromUrisAndKnownUnsupportedFormats() {
        assertTrue(isMusicFile("艺术家#片段.FLAC"))
        assertTrue(isMusicFile("smb://server/share/%E6%AD%8C%E6%9B%B2.mp3"))
        assertTrue(isMusicFile("https://example.org/song.mp3?name=cover.jpg"))
        assertFalse(isMusicFile("cover.jpg"))
        assertTrue(musicFormatIssue("https://example.org/song.WMA?name=other.mp3")!!.contains("WMA／ASF"))
        assertNotNull(musicFormatIssue("片段.dsf"))
        assertNull(musicFormatIssue("song.flac"))
        assertNull(musicFormatIssue("content://media/audio/123"))
    }
    @Test fun epgCacheFreshnessHasAnExactBoundaryAndRejectsClockRollback() {
        val fetchedAt = 1_000_000L
        assertTrue(EpgCache.fresh(fetchedAt, fetchedAt))
        assertTrue(EpgCache.fresh(fetchedAt, fetchedAt + EpgCache.FRESH_MS - 1))
        assertFalse(EpgCache.fresh(fetchedAt, fetchedAt + EpgCache.FRESH_MS))
        assertFalse(EpgCache.fresh(fetchedAt, fetchedAt - 1))
        assertFalse(EpgCache.fresh(0, fetchedAt))
    }
    @Test fun liveEpgIdentitySurvivesStorageAndDoesNotGuessAmbiguousNames() {
        val media = CatalogParser.live("#EXTM3U\n#EXTINF:-1 tvg-id=\"cctv1\" tvg-name=\"央视一套\" group-title=\"央视\",CCTV1\nhttps://example.org/live.m3u8", "source", "https://example.org/list.m3u").single()
        assertEquals("cctv1", media.tvgId)
        assertEquals("央视一套", media.tvgName)
        assertEquals(media, Media.from(media.json()))
        val source = Source("s", "直播", "https://example.org/list.m3u", -1, epgUrl = "https://example.org/epg.xml.gz")
        assertEquals(source, Source.from(source.json()))
        val guide = EpgGuide(mapOf("cctv1" to setOf("央视一套"), "duplicate" to setOf("央视一套")), emptyMap())
        assertEquals(listOf("cctv1"), guide.matchingChannels(media))
        assertEquals(2, guide.matchingChannels(media.copy(tvgId = "")).size)
        assertTrue(guide.schedule(media.copy(tvgId = "")).isEmpty())
        val mapped = EpgGuide(guide.names, mapOf("duplicate" to listOf(Programme("duplicate", "指定节目", 1, 2))))
        assertEquals("指定节目", mapped.schedule(media, "duplicate").single().title)
        assertTrue(mapped.schedule(media, "removed-channel").isEmpty())
        assertEquals(listOf("duplicate"), mapped.channelChoices(media, " DUPLICATE "))
        assertEquals(listOf("cctv1", "duplicate"), mapped.channelChoices(media, "央视一套"))
        assertTrue(mapped.channelChoices(media, "不存在的频道").isEmpty())
        val unnamed = EpgGuide(emptyMap(), mapOf("orphan" to listOf(Programme("orphan", "无声明频道节目", 1, 2))))
        assertEquals(listOf("orphan"), unnamed.channelChoices(media, ""))
        assertTrue(guide.matchingChannels(media.copy(tvgId = "missing")).isEmpty())
        assertEquals(EpgParser.timestamp("20261012080000 +0800"), EpgParser.timestamp("20261012000000"))
        assertEquals(EpgParser.timestamp("202610120100 BST"), EpgParser.timestamp("202610120000 UTC"))
        assertEquals(EpgParser.timestamp("2026"), EpgParser.timestamp("20260101000000 GMT"))
        assertEquals(EpgParser.timestamp("20261012033000 UTC"), EpgParser.timestamp(" 20261012000000\t-0330 "))
        assertEquals(EpgParser.timestamp("20240229123456 GMT"), EpgParser.timestamp("20240229123456"))
        for (zone in listOf("+0000", "-0000", "+0059", "-0030", "+0845", "-0330", "+1800", "-1800")) {
            assertEquals(zone, EpgParser.timestamp("20240229123456\t$zone"), EpgParser.timestamp(" 20240229123456 $zone "))
        }
        for (zone in listOf("+0060", "-0060", "+1801", "-1801", "+1900", "+01x0")) {
            assertTrue(zone, runCatching { EpgParser.timestamp("20240229123456 $zone") }.isFailure)
        }
        assertTrue(runCatching { EpgParser.timestamp("20260230010000 +0800") }.isFailure)
        assertTrue(runCatching { EpgParser.timestamp("202610120100 UNKNOWN") }.isFailure)
        assertTrue(runCatching { EpgParser.timestamp("202610120100 +1900") }.isFailure)
        assertTrue(runCatching { EpgParser.timestamp("202610120100 UTC GMT") }.isFailure)
    }
    @Test fun liveFallbackIsBoundedDeduplicatedAndStaysWithinOneChannel() {
        val episodes = (1..4).map { Episode("频道", "https://example.org/$it.m3u8") }
        val media = Media("channel", "source", "1", "频道", domain = "live",
            lines = listOf(PlayLine("非法", listOf(Episode("频道", "file:///secret"))), PlayLine("重复", listOf(episodes[0])), PlayLine("主线", episodes)))
        assertEquals(episodes[1], nextLiveFallback(media, setOf(episodes[0].url))?.second)
        assertNull(nextLiveFallback(media, episodes.take(3).map { it.url }.toSet()))
        assertNull(nextLiveFallback(media.copy(domain = "vod"), emptySet()))
        assertNull(nextLiveFallback(media.copy(domain = "music"), emptySet()))
        assertNull(nextLiveFallback(media.copy(lines = listOf(media.lines.first())), emptySet()))
    }
    @Test fun liveFallbackRejectsConflictingProgrammeIdsButKeepsManualLines() {
        val media = CatalogParser.live("""
            #EXTM3U
            #EXTINF:-1 tvg-id="city-a" group-title="新闻",同名频道
            https://example.org/a.m3u8
            #EXTINF:-1 tvg-id="city-b" group-title="新闻",同名频道
            https://example.org/b.m3u8
        """.trimIndent(), "source", "https://example.org/list.m3u").single()
        assertTrue(media.liveIdentityConflict)
        assertEquals(2, media.lines.size)
        assertNotEquals(liveRouteSet(media.copy(liveIdentityConflict = false)), liveRouteSet(media))
        assertNull(nextLiveFallback(Media.from(media.json()), setOf(media.lines.first().episodes.first().url)))
        val programme = Programme("city-b", "当地新闻", 1, 2)
        val guide = EpgGuide(emptyMap(), mapOf("city-b" to listOf(programme)))
        assertTrue(guide.schedule(media).isEmpty())
        assertEquals(listOf(programme), guide.schedule(media, "city-b"))
    }

    @Test fun liveRoutingUsesPlaybackEvidenceAndRejectsCoolingAndExpiredSamples() {
        val routes = (1..5).map { index ->
            val episode = Episode("频道", "https://example.org/$index.m3u8")
            PlayLine("线路 $index", listOf(episode)) to episode
        }
        val now = 2_000_000L
        val quick = LiveRouteEvidence(now, starts = listOf(350, 300, 400), lastStable = now - 5_000,
            pixels = 1280L * 720, bitrate = 2_000_000, throughput = 4_000_000)
        val clear = quick.copy(starts = listOf(900, 1100, 800), pixels = 1920L * 1080,
            bitrate = 4_000_000, throughput = 6_000_000)
        val observations = routes.map { it.second }.zip(listOf(
            LiveRouteEvidence(now, transport = true, declaredHeight = 2160),
            quick, clear, quick.copy(retryAt = now + 60_000),
            clear.copy(updatedAt = 0)
        )).toMap()
        fun rank(strategy: LiveRouteStrategy) = rankLiveRoutes(routes, observations::get, strategy, now)
        assertEquals(listOf(routes[1], routes[2], routes[0], routes[4]), rank(LiveRouteStrategy.FASTEST))
        assertEquals(routes[2], rank(LiveRouteStrategy.QUALITY).first())
        assertEquals(routes[1], rank(LiveRouteStrategy.AUTOMATIC).first())
        assertEquals(routes[1], rankLiveRoutes(routes, { episode ->
            observations[episode]?.let { if (episode == routes[2].second) it.copy(throughput = 5_000_000) else it }
        }, LiveRouteStrategy.QUALITY, now).first())
        val evenMedian = mapOf(routes[1].second to quick.copy(starts = listOf(100, 200, 600, 800)),
            routes[2].second to clear.copy(starts = listOf(300, 450, 700)))
        assertEquals(routes[1], rankLiveRoutes(routes.subList(1, 3), evenMedian::get, LiveRouteStrategy.FASTEST, now).first())

        val pair = routes.subList(1, 3)
        val previousTune = mapOf(pair[0].second to LiveRouteEvidence(now, rendered = true, lastRenderedAt = now - 1000),
            pair[1].second to LiveRouteEvidence(now, rendered = true, lastRenderedAt = now - 500))
        assertEquals(pair[1], rankLiveRoutes(pair, previousTune::get, LiveRouteStrategy.FASTEST, now).first())
        assertEquals(pair[0], rankLiveRoutes(pair, previousTune::get, LiveRouteStrategy.FASTEST, now, pair[0].second.url).first())
        assertEquals(pair[0], rankLiveRoutes(pair, previousTune::get, LiveRouteStrategy.AUTOMATIC, now).first())

        // A fresh connection probe must not refresh old frame or quality evidence.
        val stalePlayback = clear.copy(rendered = true, lastRenderedAt = 1, lastStable = 1,
            height = 1080, transport = true, probedAt = now, declaredHeight = 2160)
        val refreshed = requireNotNull(stalePlayback.freshAt(now))
        assertFalse(refreshed.rendered)
        assertFalse(refreshed.eligibleForQuality())
        assertEquals(0, refreshed.height)
        assertTrue(refreshed.transport)
        assertEquals(2160, refreshed.declaredHeight)
        assertEquals(pair[1], rankLiveRoutes(pair, { if (it == pair[0].second) stalePlayback else quick },
            LiveRouteStrategy.QUALITY, now).first())
        assertEquals(pair[1], rankLiveRoutes(pair, { if (it == pair[0].second) quick.copy(droppedFrames = 12) else quick },
            LiveRouteStrategy.AUTOMATIC, now).first())
    }
    @Test fun runtimeReferenceUsesSiteOverrideOriginAndValidCacheHint() {
        val source = Source("test", "测试", "csp_Sample", 3, origin = "https://example.org/config/tv.json",
            spider = "../code.jar;md5;09c3693dd068fd9b586f45d7d9c71916")
        val reference = RuntimeReference.from(source)
        assertEquals("https://example.org/code.jar", reference.url)
        assertEquals("com.github.catvod.spider.Sample", reference.className)
        assertTrue(reference.md5IsCacheHint)
        assertFalse(RuntimeReference(reference.url, reference.md5, reference.className).md5IsCacheHint)
        listOf(source.copy(spider = "file:///data/code.jar"), source.copy(spider = "https://user:pass@example.org/code.jar"),
            source.copy(spider = "./code.jar;md5;bad"), source.copy(url = "csp_../../secret")).forEach {
            assertTrue(runCatching { RuntimeReference.from(it) }.isFailure)
        }
        // .js api entries now resolve to the JS archive profile instead of failing.
        assertEquals(Profile.JS, RuntimeReference.from(source.copy(url = "https://example.org/code.js", spider = "https://example.org/code.js")).profile)
    }
    @Test fun runtimeArchiveRejectsHtmlJvmJarCorruptionAndTraversal() {
        fun archive(name: String, data: ByteArray): ByteArray = java.io.ByteArrayOutputStream().apply {
            java.util.zip.ZipOutputStream(this).use { zip -> zip.putNextEntry(java.util.zip.ZipEntry(name)); zip.write(data); zip.closeEntry() }
        }.toByteArray()
        val reference = RuntimeReference("https://example.org/code.jar", "", "com.github.catvod.spider.Sample")
        listOf("<!DOCTYPE html>网页".toByteArray(), archive("Sample.class", byteArrayOf(0xca.toByte(), 0xfe.toByte())),
            archive("../classes.dex", ByteArray(112)), archive("classes.dex", ByteArray(112)),
            archive("classes.dex", ByteArray(17 * 1024 * 1024))).forEach {
            assertTrue(runCatching { RuntimePackage.inspect(it, reference) }.isFailure)
        }
        assertTrue(runCatching { RuntimePackage.inspect(archive("classes.dex", ByteArray(112)), reference.copy(md5 = "0".repeat(32))) }.exceptionOrNull()?.message?.contains("MD5") == true)
        assertTrue(runCatching { RuntimePackage.inspect("\uFEFF<!DOCTYPE html><title>配置分发</title>".toByteArray(), reference) }.exceptionOrNull()?.message?.contains("返回网页") == true)
    }

    @Test fun sourceApprovalBindsOriginalSpiderSiteKey() {
        val raw = Source("internal-id", "Owned", "csp_Owned", 3, siteKey = "config-key")
        val approved = raw.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = 1)
        assertTrue(approved.runtimeApproved)
        assertFalse(approved.copy(siteKey = "other-key").runtimeApproved)
        assertEquals("config-key", Source.from(approved.json()).siteKey)
    }

    @Test fun protectedProfileRequiresPinnedRootDeclaredEntryKeyAndRuntimeUrlWithoutAutomaticApproval() {
        val source = Source("owned-protected-profile", "瓜子", "csp_WexAiGuaZiGuard", 3,
            spider = ProtectedDexProfiles.RUNTIME_URL, siteKey = "WexAiGuaZi")
        val inspection = RuntimeInspection(ProtectedDexProfiles.ROOT_SHA, 1, false, 1, 1, true,
            listOf("arm64-v8a"), true, nativeLibraries = listOf(NativeLibraryInfo("assets/wexguard_v8.so", "arm64-v8a", "a".repeat(64), 1, false)),
            protectedDexProfile = ProtectedDexProfiles.NEWWEX)
        assertTrue(inspection.protectedDexExecutable)
        assertFalse(source.runtimeApproved)
        ProtectedDexProfiles.validate(source, inspection)
        assertEquals(ProtectedDexProfiles.NEWWEX, ProtectedDexProfiles.identify(inspection.sha256, "com.github.catvod.spider.WexAiGuaZiGuard"))
        assertEquals("", ProtectedDexProfiles.identify("a".repeat(64), "com.github.catvod.spider.WexAiGuaZiGuard"))
        assertEquals("", ProtectedDexProfiles.identify(inspection.sha256, "com.github.catvod.spider.BaseSpiderGuard"))
        assertThrows(IllegalArgumentException::class.java) { ProtectedDexProfiles.validate(source.copy(siteKey = "unknown"), inspection) }
        assertThrows(IllegalArgumentException::class.java) { ProtectedDexProfiles.validate(source.copy(spider = "https://example.org/other.jar"), inspection) }
        assertThrows(IllegalArgumentException::class.java) { ProtectedDexProfiles.validate(source.copy(url = "csp_BaseSpiderGuard"), inspection) }
        assertFalse(inspection.copy(sha256 = "b".repeat(64)).protectedDexExecutable)
    }

    @Test fun nativeElfChecksAbiLoadBoundsAndSixteenKilobyteAlignment() {
        fun elf(wide: Boolean, alignment: Long): ByteArray {
            val bytes = ByteArray(512)
            val b = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, if (wide) 2 else 1, 1, 1))
            b.putShort(16, 3); b.putShort(18, if (wide) 183 else 40); b.putInt(20, 1)
            if (wide) {
                b.putLong(32, 64); b.putShort(54, 56); b.putShort(56, 1)
                b.putInt(64, 1); b.putLong(96, 512); b.putLong(104, 512); b.putLong(112, alignment)
            } else {
                b.putInt(28, 52); b.putShort(42, 32); b.putShort(44, 1)
                b.putInt(52, 1); b.putInt(68, 512); b.putInt(72, 512); b.putInt(80, alignment.toInt())
            }
            return bytes
        }
        assertTrue(NativeElf.inspect(elf(true, 16384)).aligned16kb)
        assertEquals("arm64-v8a", NativeElf.inspect(elf(true, 16384)).abi)
        assertEquals("armeabi-v7a", NativeElf.inspect(elf(false, 16384)).abi)
        assertFalse(NativeElf.inspect(elf(true, 4096)).aligned16kb)
        assertTrue(NativeElf.inspect(elf(true, 4096)).supportsPageSize(4096))
        assertFalse(NativeElf.inspect(elf(true, 4096)).supportsPageSize(16384))
        assertTrue(NativeElf.inspect(elf(true, 16384)).supportsPageSize(4096))
        assertTrue(NativeElf.inspect(elf(true, 16384)).supportsPageSize(16384))
        assertFalse(NativeElf.inspect(elf(true, 2048)).supportsPageSize(4096))
        assertFalse(NativeElf.inspect(elf(true, 16384)).supportsPageSize(12288))
        assertThrows(IllegalArgumentException::class.java) { NativeElf.inspect(elf(true, 16384).copyOf(63)) }
        assertThrows(IllegalArgumentException::class.java) { NativeElf.inspect(elf(true, 16384).apply { java.nio.ByteBuffer.wrap(this).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(72, 513) }) }
        assertThrows(IllegalArgumentException::class.java) { NativeElf.inspect(elf(true, 12288)) }
    }
    @Test fun nativeElfReadsDependencyNamesFromMappedDynamicTablesAndRejectsBrokenTables() {
        fun elf(wide: Boolean): ByteArray {
            val bytes = ByteArray(1024)
            val b = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, if (wide) 2 else 1, 1, 1))
            b.putShort(16, 3); b.putShort(18, if (wide) 183 else 40); b.putInt(20, 1)
            val stride = if (wide) 16 else 8
            if (wide) {
                b.putLong(32, 64); b.putShort(54, 56); b.putShort(56, 2)
                b.putInt(64, 1); b.putLong(80, 65536); b.putLong(96, 1024); b.putLong(104, 1024); b.putLong(112, 16384)
                b.putInt(120, 2); b.putLong(128, 192); b.putLong(136, 65536 + 192)
                b.putLong(152, (stride * 6).toLong()); b.putLong(160, (stride * 6).toLong())
            } else {
                b.putInt(28, 52); b.putShort(42, 32); b.putShort(44, 2)
                b.putInt(52, 1); b.putInt(60, 65536); b.putInt(68, 1024); b.putInt(72, 1024); b.putInt(80, 16384)
                b.putInt(84, 2); b.putInt(88, 192); b.putInt(92, 65536 + 192); b.putInt(100, stride * 6); b.putInt(104, stride * 6)
            }
            val names = "\u0000libc.so\u0000libowned.so\u0000libdep.so\u0000"
            names.toByteArray().copyInto(bytes, 400)
            listOf(5L to 65936L, 10L to names.length.toLong(), 1L to 1L,
                1L to names.indexOf("libdep").toLong(), 14L to names.indexOf("libowned").toLong(), 0L to 0L)
                .forEachIndexed { index, (tag, value) ->
                    val at = 192 + index * stride
                    if (wide) { b.putLong(at, tag); b.putLong(at + 8, value) }
                    else { b.putInt(at, tag.toInt()); b.putInt(at + 4, value.toInt()) }
                }
            return bytes
        }
        for (wide in listOf(false, true)) {
            val bytes = elf(wide)
            val result = NativeElf.inspect(bytes)
            assertEquals("libowned.so", result.soname)
            assertEquals(listOf("libc.so", "libdep.so"), result.needed)
            val stride = if (wide) 16 else 8
            fun change(at: Int, value: Long): ByteArray = bytes.copyOf().apply {
                val b = java.nio.ByteBuffer.wrap(this).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                if (wide) b.putLong(at, value) else b.putInt(at, value.toInt())
            }
            assertTrue(runCatching { NativeElf.inspect(change(192 + stride / 2, 999999)) }.isFailure)
            assertTrue(runCatching { NativeElf.inspect(change(192 + 2 * stride + stride / 2, 1024)) }.isFailure)
            assertTrue(runCatching { NativeElf.inspect(change(192 + 5 * stride, 99)) }.isFailure)
            assertTrue(runCatching { NativeElf.inspect(bytes.copyOf().apply { fill(65, 400, 432) }) }.isFailure)
        }
    }
    @Test fun nativeDependencyGraphBindsSameAbiLibraryDigestsAndDoesNotGuessSystemAvailability() {
        val owner = NativeLibraryInfo("assets/owned.so", "arm64-v8a", "a".repeat(64), 1, true, "libowned.so", listOf("libdep.so", "libc.so"))
        val dependency = NativeLibraryInfo("assets/dependency-v8.so", "arm64-v8a", "b".repeat(64), 1, true, "libdep.so")
        val otherAbi = dependency.copy(entry = "assets/dependency-v7.so", abi = "armeabi-v7a", sha256 = "c".repeat(64))
        val edges = nativeDependencyEdges(listOf(owner, dependency, otherAbi))
        assertEquals(dependency.sha256, edges.first().packagedSha256)
        assertEquals(dependency.entry, edges.first().packagedEntry)
        assertEquals("", edges.last().packagedEntry)
        assertEquals("", nativeDependencyEdges(listOf(owner, otherAbi)).first().packagedSha256)
        assertThrows(IllegalArgumentException::class.java) { nativeDependencyEdges(listOf(owner, dependency, dependency.copy(entry = "other.so"))) }
    }
    @Test fun liveRejectsWebPagesAndDoesNotInventChannelsFromLooseText() {
        assertTrue(runCatching { CatalogParser.live("\uFEFF<!DOCTYPE html><html>错误页面</html>", "test", "https://example.org/list") }.isFailure)
        assertTrue(runCatching { CatalogParser.live("<!-- 广告 -->\n<!DOCTYPE html><html>网页中的,相对路径</html>", "test", "https://example.org/list") }.isFailure)
        assertFalse(CatalogParser.isWebPage("""{"list":[{"vod_content":"<html>正文</html>"}]}"""))
        val rows = CatalogParser.live("2026-08-27 14:06:22\n#EXTM3U\n#EXTINF:-1,频道\nchannel.m3u8\nhttps://example.org/direct.m3u8", "test", "https://example.org/list")
        assertEquals(2, rows.size)
        assertEquals("https://example.org/channel.m3u8", rows.first().lines.first().episodes.first().url)
    }
    @Test fun androidProfilesRetainRuntimeParametersAcrossStorage() {
        val imported = CatalogParser.import("""{"spider":"https://example.org/root.jar;md5;abc","sites":[{"key":"a","name":"A","type":3,"api":"csp_Test","ext":{"url":"./rules.json","flags":[1,2]},"searchable":0},{"key":"b","type":3,"api":"csp_Other","jar":"./other.jar","ext":"token"}]}""", "https://example.org/tv.json")
        val a = Source.from(imported.sources[0].json())
        assertEquals("https://example.org/root.jar;md5;abc", a.spider)
        val config = org.json.JSONObject(a.siteConfig)
        assertEquals("./rules.json", config.getJSONObject("ext").getString("url"))
        assertEquals(0, config.getInt("searchable"))
        assertFalse(a.supported)
        assertEquals("./other.jar", imported.sources[1].spider)
        assertEquals("", Source.from(a.json().apply { remove("spider"); remove("siteConfig") }).spider)
    }
    @Test fun searchCapabilityPreservesBrowsingAndDefaultCompatibility() {
        val source = Source("search-capability", "自有", "https://example.org/api", 1)
        for (config in listOf("", "{}", "{\"searchable\":1}", "{\"searchable\":2}", "{\"quickSearch\":0}"))
            assertTrue(Source.from(source.copy(siteConfig = config).json()).searchable)
        for (config in listOf("{\"searchable\":0}", "{\"searchable\":\"0\"}")) {
            val disabled = Source.from(source.copy(siteConfig = config).json())
            assertFalse(disabled.searchable); assertTrue(disabled.supported); assertTrue(disabled.enabled)
        }
        assertFalse(source.copy(kind = -1).searchable)
        assertFalse(source.copy(kind = 3, siteConfig = "{\"searchable\":1}").supported)
    }
    @Test fun rootPlaybackFlagsRoundTripBindApprovalAndKeepLegacyEmptyDigest() {
        val text = """{"spider":"https://example.org/own.jar","flags":["qq","youku","qq"],"sites":[{"key":"a","type":3,"api":"csp_A","flags":["site-local"]},{"key":"b","type":3,"api":"csp_B"}]}"""
        val sources = CatalogParser.import(text, "https://example.org/tv.json").sources
        assertTrue(sources.all { it.vipFlags == listOf("qq", "youku", "qq") })
        val source = Source.from(sources.first().json())
        assertEquals(listOf("qq", "youku", "qq"), source.vipFlags)
        assertEquals("site-local", JSONObject(source.siteConfig).getJSONArray("flags").getString(0))
        val approved = source.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = source.configDigest, runtimeApprovedAt = 1)
        assertTrue(approved.runtimeApproved)
        assertFalse(approved.copy(vipFlags = listOf("youku", "qq")).runtimeApproved)
        val empty = source.copy(vipFlags = emptyList())
        assertEquals(stableId(empty.id, empty.url, empty.origin, empty.configBase, empty.spider, empty.siteConfig, empty.headers.toSortedMap().toString(), empty.siteKey), empty.configDigest)
        assertEquals(empty.configDigest, Source.from(empty.json().apply { remove("vipFlags") }).configDigest)
        assertEquals(source.id, empty.id)
    }
    @Test fun playbackFlagsRejectMalformedOrUnboundedMetadata() {
        for (raw in listOf<Any>(JSONObject(), "qq", JSONArray().put(1), JSONArray().put(""), JSONArray().put("bad\nflag"), JSONArray().put("x".repeat(129)), JSONArray(List(257) { "qq" })))
            assertThrows(IllegalArgumentException::class.java) { playbackFlags(raw) }
        assertTrue(playbackFlags(null).isEmpty()); assertTrue(playbackFlags(JSONObject.NULL).isEmpty())
    }
    @Test fun configuredCategoryNamesFilterAndOrderWithoutRewritingIds() {
        val source = Source("owned-categories", "自有分类", "https://example.org/api", 1, siteConfig = """{"categories":["剧集","电影","剧集"]}""")
        val input = listOf(Category("1", "电影"), Category("3", "综艺"), Category("2", "剧集"))
        assertEquals(listOf("2", "1"), source.visibleCategories(input).map { it.id })
        assertEquals(input, source.copy(siteConfig = """{"categories":[]}""").visibleCategories(input))
        assertEquals(input, source.copy(siteConfig = """{"categories":["不存在"]}""").visibleCategories(input))
        assertEquals(input, source.copy(siteConfig = "{}").visibleCategories(input))
    }
    @Test fun categoryDeclarationsDistinguishMissingFromExplicitEmpty() {
        val source = Source("owned-categories", "自有分类", "https://example.org/api", 4)
        assertFalse(CatalogParser.json("""{"list":[]}""", source).categoriesProvided)
        for (raw in listOf("[]", "null")) {
            val page = CatalogParser.json("""{"class":$raw,"list":[]}""", source)
            assertTrue(page.categoriesProvided); assertTrue(page.categories.isEmpty())
        }
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.json("""{"class":"bad","list":[]}""", source) }
    }
    @Test fun categoryConfigurationRejectsMalformedOrUnboundedLists() {
        val source = Source("owned-categories", "自有分类", "https://example.org/api", 1)
        for (value in listOf<Any>(JSONObject(), JSONArray().put(1), JSONArray().put(""), JSONArray().put("bad\nname"), JSONArray(List(501) { "电影" })))
            assertThrows(IllegalArgumentException::class.java) { source.copy(siteConfig = JSONObject().put("categories", value).toString()).visibleCategories(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { source.visibleCategories(List(501) { Category("$it", "电影") }) }
    }
    @Test fun episodePagesKeepIdentityAcrossSortAndBoundaries() {
        val episodes = (1..103).map { Episode("第${it}集", "https://example.org/$it") }
        assertEquals(6, episodeWindow(episodes, false, 0).pageCount)
        assertEquals(20, episodeWindow(episodes, false, 0).entries.size)
        assertEquals(3, episodeWindow(episodes, false, 99).entries.size)
        val anchor = episodeKey(episodes[21])
        assertEquals(1, episodePageFor(episodes, false, anchor))
        assertEquals(4, episodePageFor(episodes, true, anchor))
        assertTrue(episodeWindow(episodes, true, episodePageFor(episodes, true, anchor)).entries.contains(episodes[21]))
        assertEquals(episodes.last(), episodeWindow(episodes, true, 0).entries.first())
        assertEquals(1, episodeWindow(emptyList(), false, 0).pageCount)
        assertTrue(episodeWindow(emptyList(), true, -1).entries.isEmpty())
        assertEquals(0, episodePageFor(episodes, false, "removed"))
    }
    @Test fun longEpisodePagesReadOnlyVisibleEntriesAndVerifySavedIndexByUrl() {
        val reads = mutableListOf<Int>()
        val episodes = object : AbstractList<Episode>(), java.util.RandomAccess {
            override val size = 4003
            override fun get(index: Int): Episode {
                require(index in indices)
                reads += index
                return Episode("同名剧集", "https://example.org/$index")
            }
        }
        for (descending in listOf(false, true)) {
            for (page in listOf(0, 67, 200)) {
                val window = episodeWindow(episodes, descending, page)
                val offset = page * EPISODES_PER_PAGE
                val expected = (offset until minOf(episodes.size, offset + EPISODES_PER_PAGE)).map {
                    if (descending) episodes.lastIndex - it else it
                }
                assertEquals(expected, window.entries.map { it.url.substringAfterLast('/').toInt() })
                assertEquals(expected.sorted(), reads.sorted())
                reads.clear()
            }
        }
        val index = 1943
        val key = episodeKey(episodes[index])
        reads.clear()
        assertEquals(102, episodePageFor(episodes, true, key, indexHint = index))
        assertEquals(listOf(index), reads)
        reads.clear()
        assertEquals(0, episodePageFor(episodes, true, "", indexHint = index))
        assertTrue(reads.isEmpty())
        // Same names at every position: an outdated index must resolve by the stored name and URL.
        assertEquals(97, episodePageFor(episodes, false, key, indexHint = 17))
        assertEquals(0, episodePageAtIndex(episodes.size, true, -1))
        assertEquals(0, episodePageAtIndex(episodes.size, false, episodes.size))
        assertEquals(102, episodePageAtIndex(episodes.size, true, index))

        val source = mutableListOf(Episode("首集", "https://example.org/1"), Episode("末集", "https://example.org/2"))
        val snapshot = episodeWindow(source, true, 0).entries
        source.clear()
        assertEquals(listOf("末集", "首集"), snapshot.map { it.name })
    }

    @Test fun episodeNavigationNeverGuessesMissingOrAmbiguousIdentity() {
        val a = Episode("第一集", "https://example.org/a")
        val b = Episode("第二集", "https://example.org/b")
        val line = PlayLine("主线", listOf(a, b))
        assertEquals(b, followingEpisode(line, a))
        assertNull(followingEpisode(line, b))
        assertNull(followingEpisode(line, a.copy(url = "https://example.org/removed")))
        assertEquals(b, matchingEpisode(line, "第二集"))
        assertNull(matchingEpisode(line, "不存在"))
        assertNull(matchingEpisode(line.copy(episodes = listOf(b, b.copy(url = "https://example.org/other"))), "第二集"))
    }
    @Test fun nasPathsPreserveUnicodeAndEnforceAuthorizedRoot() {
        val root = NasLocation.parse("smb://192.168.1.30/网路云盘1/音乐")
        assertEquals("网路云盘1", root.share)
        assertEquals("音乐", root.path)
        assertEquals(root, NasLocation.parse(root.url()))
        assertTrue(root.contains(root.copy(path = "音乐/中文专辑/曲目.flac")))
        assertFalse(root.contains(root.copy(path = "音乐备份/曲目.flac")))
        assertFalse(root.contains(root.copy(host = "192.168.1.31")))
        listOf("smb://user:secret@server/Music", "smb://server", "smb://server/share/../secret", "smb://server/share/%2e%2e/secret", "smb://server/share?password=secret", "smb://server/share/a%5cb").forEach {
            assertTrue("Must reject $it", runCatching { NasLocation.parse(it) }.isFailure)
        }
    }
    @Test fun lyricsSupportEncodingMultipleTimestampsAndOffsets() {
        val lrc = "[ti:原创样本]\n[offset:+100]\n[00:02.12][00:04.123]第二行\n[00:01.5]第一行\n[00:65]无效秒数"
        listOf(lrc.toByteArray(), ("\uFEFF" + lrc).toByteArray(Charsets.UTF_16LE), lrc.toByteArray(java.nio.charset.Charset.forName("GB18030"))).forEach { bytes ->
            val lyrics = LyricsParser.parse(bytes)
            assertEquals(listOf(1500L, 2120L, 4123L), lyrics.lines.map { it.time })
            assertEquals(1, lyrics.active(2020, 0))
            assertEquals(0, lyrics.active(2020, -100))
            assertEquals(-1, lyrics.active(0, 0))
        }
        assertEquals("纯文本歌词", LyricsParser.parse("[ar:原创作者]\n纯文本歌词".toByteArray()).plain)
        assertTrue(runCatching { LyricsParser.parse(ByteArray(1024 * 1024 + 1)) }.isFailure)
        assertTrue(runCatching { ByteArray(9).inputStream().readBytesBounded(8) }.isFailure)
    }
    @Test fun musicQueueRoundTripPreservesDuplicateSongsAndOrder() {
        val song = Media("song", "local", "1", "测试音", domain = "music")
        val episode = Episode("完整曲目", "content://test/music/1")
        val rows = listOf(QueuedSong("instance-b", song, episode, "本地", removeAfterPlay = true), QueuedSong("instance-a", song, episode, "本地"))
        val state = MusicSessionState(rows, "instance-a", 12345, 2, true)
        assertEquals(state, MusicSessionState.from(state.queueJson(), state.currentId, state.position, state.repeatMode, state.shuffle))
        assertTrue(runCatching { MusicSessionState.from(state.copy(queue = listOf(rows[0], rows[0])).queueJson(), "", 0, 0, false) }.isFailure)
        assertTrue(MusicSessionState.from("[]", "", -1, 99, false).queue.isEmpty())
        assertEquals(0L, MusicSessionState.from("[]", "", -1, 0, false).position)
        val legacy = org.json.JSONArray(state.queueJson()).apply { getJSONObject(0).remove("removeAfterPlay") }
        assertFalse(MusicSessionState.from(legacy.toString(), "instance-b", 0, 0, false).queue.first().removeAfterPlay)
    }
    @Test fun musicNavigationTracksVisitsInsteadOfPermutationPredecessors() {
        var state = MusicNavigation(order = listOf("a", "b", "c"))
        state = state.visit("a").visit("c").visit("b")
        assertEquals(listOf("a", "c", "b"), state.history)
        state = state.copy(cursor = 1)
        assertEquals(state, state.visit("c"))
        state = state.visit("d")
        assertEquals(listOf("a", "c", "d"), state.history)
        state = state.retain(setOf("a", "d"))
        assertEquals(listOf("a", "d"), state.history)
        assertEquals(1, state.cursor)
        assertEquals(state, MusicNavigation.from(state.json()))
        assertEquals(MusicNavigation(), state.retain(emptySet()))
    }
    @Test fun resumeMatchesIdentityAfterLineAndEpisodeReordering() {
        val media = Media("m", "s", "1", "样本", lines = listOf(
            PlayLine("备用", listOf(Episode("第02集", "https://example.org/b2"))),
            PlayLine("主线", listOf(Episode("第03集", "https://example.org/a3"), Episode("第02集", "https://example.org/a2")))
        ))
        val history = History(media, "第02集", 12000, 60000, 1, "主线")
        assertEquals(1 to 1, resumeSelection(media, history))
        assertEquals(0 to 0, resumeSelection(media, history.copy(line = "已删除线路")))
        assertEquals(-1 to -1, resumeSelection(media, history.copy(episode = "已下架剧集")))
    }
    @Test fun userProvidedSourceFile() {
        val text = javaClass.getResourceAsStream("/user-sources.json")!!.bufferedReader().use { it.readText() }
        val result = CatalogParser.import(text, "content://test/user-sources.json")
        assertEquals(60, result.sources.size)
        assertEquals(28, result.sources.count { it.kind == 1 })
        assertEquals(1, result.sources.count { it.kind == 0 })
        assertEquals(31, result.sources.count { it.kind == -1 })
        assertTrue(result.warnings.isEmpty())
        assertTrue(result.sources.any { source -> source.headers.keys.any { it.equals("User-Agent", true) } })
        result.sources.forEach { assertEquals(it, Source.from(it.json())) }
    }
    @Test fun onlyRuntimeRepliesCanCarryProxyLeases() {
        val text = """{"url":"http://127.0.0.1:1234/proxy/owned","freedeskLease":"00000000-0000-0000-0000-000000000001"}"""
        assertEquals("", ResolvedPlayback.parse(text, "").lease)
        assertEquals("00000000-0000-0000-0000-000000000001", ResolvedPlayback.parse(text, "", runtimeLease = true).lease)
        assertTrue(runCatching { ResolvedPlayback.parse(text.replace("00000000-0000-0000-0000-000000000001", "not-a-token"), "", runtimeLease = true) }.isFailure)
    }
    @Test fun runtimeApprovalBindsConfigurationAndSurvivesHealthUpdates() {
        val raw = Source("runtime", "测试", "csp_Test", 3, spider = "https://example.org/test.jar", siteConfig = "{}")
        val approved = raw.copy(runtimeSha256 = "a".repeat(64), runtimeConfigDigest = raw.configDigest, runtimeApprovedAt = 1)
        assertTrue(approved.runtimeApproved)
        assertEquals(approved, Source.from(approved.json()))
        assertTrue(approved.copy(health = "已检查", checkedAt = 99, enabled = false).runtimeApproved)
        assertFalse(approved.copy(spider = "https://example.org/new.jar").runtimeApproved)
        assertFalse(approved.copy(siteConfig = "{\"ext\":\"new\"}").runtimeApproved)
        assertFalse(approved.copy(headers = mapOf("User-Agent" to "new")).runtimeApproved)
        assertFalse(approved.copy(runtimeApprovedAt = 0).supported)
    }
    @Test fun lyricCandidatesKeepRecordingVersionsAndExplainRanking() {
        val media = Media("sample", "local", "", "Same Song (Live 2024)", artist = "Artist", album = "Stage", durationMs = 180000)
        val studio = LyricsCandidate("1", "Same Song", "Artist", "Studio", 180000, "text", false)
        val live = studio.copy(id = "2", title = media.title, album = "Stage")
        val cover = live.copy(id = "3", artist = "Another Artist")
        assertTrue(LyricsMatching.compare(media, live).rank > LyricsMatching.compare(media, studio).rank)
        assertTrue(LyricsMatching.compare(media, live).rank > LyricsMatching.compare(media, cover).rank)
        assertTrue(LyricsMatching.compare(media, studio).reasons.contains("版本标记不同"))
        assertEquals(setOf("live", "2024"), LyricsMatching.versions(media.title))
        assertEquals(setOf("remix", "伴奏"), LyricsMatching.versions("Ｓｏｎｇ (Remix) 伴奏"))
        assertNotEquals(LyricsMatching.normalize("Song"), LyricsMatching.normalize("Song (Cover)"))
        assertTrue(LyricsMatching.compare(media.copy(artist = "", durationMs = 0), live).reasons.contains("缺少可比较时长"))
    }
    @Test fun lyricProviderParsingAndRetryAfterRespectBoundaries() {
        val input = """[{"id":1,"trackName":"Own","artistName":"Artist","albumName":null,"duration":12.5,"syncedLyrics":"[00:01.00]original","plainLyrics":null},{"id":2,"trackName":"Instrumental","artistName":"Artist","instrumental":true},{"id":-1,"trackName":"invalid"}]"""
        val rows = MusicLyricsOnline.parse(input.toByteArray())
        assertEquals(2, rows.size); assertEquals(12500L, rows.first().durationMs)
        assertEquals("original", rows.first().lyrics().lines.first().text)
        assertTrue(rows.last().instrumental); assertEquals("", rows.last().text)
        assertNotEquals(rows.first().revision, rows.first().copy(text = "changed").revision)
        val preview = rows.first().copy(text = (1..10).joinToString("\n") { "x".repeat(1000) }).preview()
        assertEquals(5, preview.lines().size); assertTrue(preview.lines().all { it.length == 301 && it.endsWith("…") })
        assertEquals(121000L, MusicLyricsOnline.retryAt("120", 1000))
        assertEquals(61000L, MusicLyricsOnline.retryAt("invalid", 1000))
        assertEquals(1445412480000L, MusicLyricsOnline.retryAt("Wed, 21 Oct 2015 07:28:00 GMT", 0))
        assertEquals(Long.MAX_VALUE, MusicLyricsOnline.retryAt(Long.MAX_VALUE.toString(), 0))
        assertTrue(runCatching { MusicLyricsOnline.parse("{}".toByteArray()) }.isFailure)
        assertTrue(runCatching { MusicLyricsOnline.parse("""[{"id":1.2,"trackName":"invalid"}]""".toByteArray()) }.isFailure)
    }
    @Test fun artworkMetadataKeepsReleaseIdentityAndRestrictsFrontImages() {
        val id = "11111111-1111-1111-1111-111111111111"
        val metadata = """{"count":1,"releases":[{"id":"$id","title":"Original Album","artist-credit":[{"name":"Original Artist","joinphrase":" & "},{"artist":{"name":"Guest"}}],"date":"2024","country":"CN","status":"Official","disambiguation":"live edition","release-group":{"primary-type":"Album","secondary-types":["Live"]}}]}"""
        val release = MusicArtworkOnline.parseReleases(metadata.toByteArray(), 0).releases.single()
        assertEquals("Original Artist & Guest", release.artist); assertTrue(release.version.contains("live edition")); assertTrue(release.version.contains("Live"))
        assertTrue(release.reasons(Media("compilation", "local", "", "Track", artist = "Different Track Artist", albumArtist = release.artist)).contains("发行艺人一致"))
        assertEquals("\"a\\\"b\\\\c\"", MusicArtworkOnline.quoted("a\"b\\c"))
        val fronts = MusicArtworkOnline.parseFronts("""{"release":"https://musicbrainz.org/release/$id","images":[{"id":"1","front":false,"image":"https://example.org/artist.jpg"},{"id":"2","front":true,"approved":false,"image":"http://coverartarchive.org/release/$id/2.jpg"},{"id":"3","front":true,"approved":true,"image":"http://coverartarchive.org/release/$id/3.jpg","thumbnails":{"500":"http://coverartarchive.org/release/$id/3-500.jpg"}}]}""".toByteArray(), id)
        assertEquals(listOf("3", "2"), fronts.map { it.id }); assertTrue(fronts.first().url.endsWith("500.jpg"))
        assertEquals("https", MusicArtworkOnline.checkedImageUrl(fronts.first().url, id).scheme)
        assertEquals("archive.org", MusicArtworkOnline.checkedImageUrl("https://archive.org/download/mbid-$id/mbid-$id-3.jpg", id).host)
        assertEquals("coverartarchive.org", MusicArtworkOnline.checkedArchiveUrl("https://coverartarchive.org/release/$id", id, metadata = true).host)
        assertEquals("archive.org", MusicArtworkOnline.checkedArchiveUrl("https://archive.org/download/mbid-$id/index.json", id, metadata = true).host)
        listOf("http://127.0.0.1/secret", "https://archive.org.evil.example/mbid-$id/a.jpg", "https://user:pass@archive.org/download/mbid-$id/a.jpg", "https://coverartarchive.org:8443/release/$id/3.jpg", "https://coverartarchive.org/release/22222222-2222-2222-2222-222222222222/3.jpg").forEach {
            assertTrue("Reject $it", runCatching { MusicArtworkOnline.checkedImageUrl(it, id) }.isFailure)
        }
        assertTrue(runCatching { MusicArtworkOnline.parseFronts("""{"release":"https://musicbrainz.org/release/22222222-2222-2222-2222-222222222222","images":[]}""".toByteArray(), id) }.isFailure)
    }
    @Test fun localM3uImportAcceptsFileAndContentOrigins() {
        val body = """
            #EXTM3U
            #EXTINF:-1 group-title="央视",CCTV1
            http://example.org/a.m3u8
        """.trimIndent()
        listOf("file:///sdcard/Download/live.m3u", "content://media/external/file/42").forEach { origin ->
            val result = CatalogParser.import(body, origin)
            val source = result.sources.single()
            assertEquals(-1, source.kind)
            assertEquals(origin, source.origin)
            assertEquals(origin, source.url)
            assertEquals(origin, source.configBase)
            assertEquals(stableId(origin), source.id)
        }
        // pairing:// 是手机推送配置的一次性通道，导入后无法再次读取，必须继续拒绝。
        listOf("javascript:alert(1)", "pairing://1712345678", "ftp://example.org/live.m3u").forEach {
            assertTrue("Reject $it", runCatching { CatalogParser.import(body, it) }.isFailure)
        }
    }

    @Test fun multiLinePlaylistKeepsFiveLinesInFileOrder() {
        val urls = (1..5).map { "http://example.org/e$it.m3u8" }
        val body = "#EXTM3U\n" + urls.joinToString("\n") { "#EXTINF:-1 group-title=\"卫视\",湖南卫视\n$it" }
        val channels = CatalogParser.live(body, "s", "http://example.org/list.m3u")
        assertEquals(1, channels.size)
        val media = channels.single()
        assertEquals(5, media.lines.size)
        assertEquals((1..5).map { "线路 $it" }, media.lines.map { it.name })
        assertEquals(urls, media.lines.map { it.episodes.single().url })
        // 同 group 但不同名称必须拆成两个频道，不能并成线路。
        val twoNames = CatalogParser.live("""
            #EXTM3U
            #EXTINF:-1 group-title="卫视",湖南卫视
            http://example.org/a.m3u8
            #EXTINF:-1 group-title="卫视",浙江卫视
            http://example.org/b.m3u8
        """.trimIndent(), "s", "http://example.org/list.m3u")
        assertEquals(2, twoNames.size)
    }

    @Test fun sourceAndPlaylistBoundaries() {
        val origin = "https://example.org/config/main.json"
        val result = CatalogParser.import("""{"sites":[{"key":"a","name":"站点","type":1,"api":"../api"},{"key":"b","type":3,"api":"csp_Test"}]}""", origin)
        assertEquals("https://example.org/api", result.sources[0].url)
        assertFalse(result.sources[1].supported)
        assertEquals(1, result.warnings.size)
        listOf("file:///etc/passwd", "javascript:alert(1)", "https://user:pass@example.org/").forEach {
            assertTrue(runCatching { CatalogParser.httpUrl(it) }.isFailure)
        }
        val channels = CatalogParser.live("""
            #EXTM3U
            #EXTINF:-1 group-title="新闻",频道
            https://example.org/a.m3u8
            #EXTINF:-1 group-title="新闻",频道
            https://example.org/b.m3u8
            #EXTINF:-1 group-title="新闻",频道
            https://example.org/a.m3u8
        """.trimIndent(), "s", origin)
        assertEquals(1, channels.size)
        assertEquals(2, channels.single().lines.size)
        val source = result.sources.first()
        val page = CatalogParser.json("""{"list":[{"vod_id":"7","vod_name":"测试","vod_play_from":"甲${'$'}${'$'}${'$'}乙","vod_play_url":"第一集${'$'}https://example.org/a#第二集${'$'}https://example.org/b${'$'}${'$'}${'$'}播放${'$'}https://example.org/c"}]}""", source)
        assertEquals(2, page.media.single().lines.size)
        assertEquals(2, page.media.single().lines.first().episodes.size)
        assertEquals(page.media.single(), Media.from(page.media.single().json()))
        assertNotEquals(stableId("a", "bc"), stableId("ab", "c"))
    }
    @Test fun siteIdentitySurvivesApiChangesAndRepositoriesDoNotCollide() {
        val config = { api: String, key: String -> """
            {"sites":[{"key":"$key","name":"站点","type":1,"api":"$api"}]}
        """.trimIndent() }
        val first = CatalogParser.import(config("https://example.org/a.json", "k1"), "https://example.org/config.json")
        val second = CatalogParser.import(config("https://example.org/b.json", "k1"), "https://example.org/config.json")
        assertEquals(first.sources.single().id, second.sources.single().id)
        assertEquals("k1", second.sources.single().siteKey)
        val other = CatalogParser.import(config("https://example.org/a.json", "k1"), "https://other.example/config.json")
        assertNotEquals(first.sources.single().id, other.sources.single().id)
        val unnamed = CatalogParser.import("""{"sites":[{"name":"未命名","type":0,"api":"https://example.org/c.xml"}]}""", "https://example.org/config.json")
        assertEquals("未命名", unnamed.sources.single().siteKey)
        assertEquals("https://example.org/config.json", first.origin)
    }
    @Test fun importEnforcesDocumentedBudgetLimits() {
        val many = (1..501).joinToString(",") { """{"key":"k$it","name":"n$it","type":0,"api":"https://example.org/$it.json"}""" }
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.import("""{"sites":[$many]}""", "https://example.org/config.json") }
        val warehouses = (1..21).joinToString(",") { """{"name":"w$it","url":"https://example.org/$it.json"}""" }
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.import("""{"urls":[$warehouses],"sites":[]}""", "https://example.org/config.json") }
        val oversized = "x".repeat(4 * 1024 * 1024 + 16)
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.import(oversized, "https://example.org/config.json") }
    }
    @Test fun externalSubtitlesParseSrtAndAssWithOffsets() {
        val srt = """
            1
            00:00:01,000 --> 00:00:04,000
            <i>第一行</i>
            2
            00:00:05,500 --> 00:00:07,250
            第二行
        """.trimIndent().toByteArray()
        val file = SubtitleFile.parse("外挂.srt", srt)
        assertEquals(2, file.cues.size)
        assertEquals("第一行", file.active(2000, 0)?.text)
        assertEquals("第一行", file.active(100, 1900)?.text)
        assertEquals("第二行", file.active(6000, -500)?.text)
        assertNull(file.active(4500, 0))
        val ass = """
            [Script Info]
            Title: 自有
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:02.00,0:00:03.50,Default,,0,0,0,,{\i1}斜体文本\N第二行
        """.trimIndent().toByteArray()
        val sheet = SubtitleFile.parse("外挂.ass", ass)
        assertEquals(1, sheet.cues.size)
        assertEquals(2000L, sheet.cues.single().startMs)
        assertEquals("斜体文本 第二行", sheet.active(2500, 0)?.text)
        assertThrows(IllegalArgumentException::class.java) { SubtitleFile.parse("坏.srt", "没有时间轴".toByteArray()) }
    }
    @Test fun migrationPreviewValidatesSchemaAndCounts() {
        val packageText = JSONObject().apply {
            put("schemaVersion", 1)
            put("favorites", JSONArray().put(JSONObject().put("id", "f1").put("payload", Media("f1", "s", "r", "片名").json())))
            put("history", JSONArray().put(JSONObject().put("payload", Media("h1", "s", "r", "片名").json()).put("episode", "第1集").put("position", 100).put("duration", 200)))
            put("playlists", JSONArray().put(JSONObject().put("id", "p1").put("name", "歌单").put("tracks", JSONArray()).put("revision", 0)))
            put("sources", JSONArray().put(JSONObject().put("id", "s1").put("payload", Source("s1", "原创站点", "https://example.org/api", 1).json())))
            put("searches", JSONArray().put("关键词"))
        }.toString()
        val preview = Migration.preview(packageText)
        assertEquals(2, preview.schemaVersion)
        assertEquals(1, preview.favorites); assertEquals(1, preview.history); assertEquals(1, preview.playlists); assertEquals(1, preview.sources); assertEquals(1, preview.searches)
        assertTrue(preview.warnings.any { it.contains("凭证") })
        assertThrows(IllegalArgumentException::class.java) { Migration.preview("""{"schemaVersion":99}""") }
        assertThrows(IllegalArgumentException::class.java) { Migration.preview("""{"schemaVersion":1}""") }
        assertThrows(IllegalArgumentException::class.java) { Migration.preview("不是 JSON") }
    }
    @Test fun migrationNormalizesLegacyRowsAndDoesNotCarrySecretsOrApprovals() {
        val source = Source("s", "Original", "https://user:password@example.org/api?token=SOURCE_SECRET", 3,
            origin = "https://example.org/config?key=ORIGIN_SECRET", headers = mapOf("Authorization" to "AUTH_SECRET"),
            spider = "https://example.org/code?token=JAR_SECRET", siteConfig = "{\"ext\":\"EXT_SECRET\"}",
            runtimeSha256 = "a".repeat(64), runtimeApprovedAt = 100, webParseApproved = true)
        val music = Media("m", "local", "C:\\PRIVATE_PATH\\song.wav", "Original", domain = "music", musicDirectory = "PRIVATE_DIRECTORY",
            lines = listOf(PlayLine("original", listOf(Episode("song", "https://example.org/audio?token=PLAY_SECRET")))))
        val input = JSONObject().put("schemaVersion", 1).put("unknown", "UNKNOWN_SECRET")
            .put("sources", JSONArray().put(source.json()))
            .put("favorites", JSONArray().put(music.json()))
            .put("playlists", JSONArray().put(JSONObject().put("id", "p").put("name", "List").put("revision", 1)
                .put("unknown", "ROW_SECRET").put("tracks", JSONArray().put(JSONObject().put("id", "item").put("media", music.json()).put("extra", "ITEM_SECRET")))))
        val normalized = Migration.prepare(input.toString())
        val row = normalized.getJSONArray("sources").getJSONObject(0)
        assertEquals("s", row.getString("id"))
        val portable = Source.from(row.getJSONObject("payload"))
        assertFalse(portable.runtimeApproved); assertFalse(portable.enabled); assertFalse(portable.webParseApproved)
        assertEquals("https://example.org/api", portable.url); assertEquals("", portable.spider); assertEquals("", portable.siteConfig)
        val text = normalized.toString()
        listOf("password", "SECRET", "PRIVATE_PATH", "PRIVATE_DIRECTORY").forEach { assertFalse("Portable package leaked $it", text.contains(it)) }
        assertEquals("", Media.from(normalized.getJSONArray("favorites").getJSONObject(0).getJSONObject("payload")).lines.first().episodes.first().url)
        assertEquals(text, Migration.prepare(text).toString())
    }
    @Test fun migrationRejectsMalformedTrailingRowsDuplicateIdentitiesAndWrongSections() {
        val media = Media("m", "s", "r", "Original").json()
        fun document(rows: JSONArray) = JSONObject().put("schemaVersion", 2).put("favorites", rows).toString()
        assertThrows(Exception::class.java) { Migration.prepare(document(JSONArray().put(media).put(JSONObject().put("id", "bad")))) }
        assertThrows(Exception::class.java) { Migration.prepare(document(JSONArray().put(media).put(media))) }
        assertThrows(Exception::class.java) { Migration.prepare(JSONObject().put("schemaVersion", 2).put("favorites", "wrong-type").toString()) }
        val wrongIdentity = JSONObject().put("id", "another").put("payload", media)
        assertThrows(Exception::class.java) { Migration.prepare(document(JSONArray().put(wrongIdentity))) }
        val negative = JSONObject().put("payload", media).put("position", -1)
        assertThrows(Exception::class.java) { Migration.prepare(JSONObject().put("schemaVersion", 2).put("history", JSONArray().put(negative)).toString()) }
    }
    @Test fun televisionCanvasUsesWindowPixelsWithoutChangingSystemDensity() {
        assertEquals(1.5f, televisionLayoutDensity(1920, 1080, 2f, true), 0.001f)
        assertEquals(1f, televisionLayoutDensity(1280, 720, 2f, true), 0.001f)
        assertEquals(3f, televisionLayoutDensity(3840, 2160, 2f, true), 0.001f)
        assertEquals(2f, televisionLayoutDensity(1920, 1080, 2f, false), 0.001f)
        assertEquals(1f, televisionLayoutDensity(1920, 720, 2f, true), 0.001f)
        assertThrows(IllegalArgumentException::class.java) { televisionLayoutDensity(0, 720, 2f, true) }
    }
    @Test fun nestedHtmlSelectorsKeepEveryItemAndDecodeAttributes() {
        val html = """<div class='list'><div class='item'><a href='/one?a=1&amp;b=2'>第一 &amp; 条</a></div><div class='item'><a href="/two">第二条</a></div></div>"""
        val items = DrpyPdf.elements(html, ".list&&.item&&a")
        assertEquals(2, items.length())
        assertEquals("第一 & 条", DrpyPdf.value(items.getString(0), "a&&Text"))
        assertEquals("/one?a=1&b=2", DrpyPdf.value(items.getString(0), "a&&href"))
        assertEquals("/two", DrpyPdf.value(html, ".item:nth-child(2)&&a&&href"))
    }

    @Test fun jsArchiveProfileInspectsWhitelistAndRejectsForbiddenTokens() {
        val jsSource = Source("js1", "JS 站", "https://example.org/spider.js", 3,
            spider = "https://example.org/spider.js;md5;d41d8cd98f00b204e9800998ecf8427e", origin = "https://example.org/config.json")
        val reference = RuntimeReference.from(jsSource)
        assertEquals(Profile.JS, reference.profile)
        assertEquals("", reference.className)
        assertThrows(IllegalArgumentException::class.java) { RuntimeReference.from(jsSource.copy(url = "https://example.org/other", spider = "https://example.org/other")) }
        val script = """
            function home() { const page = req('https://example.org/list'); return setResult(pdfa(page, '.item')) }
            function detail(id) { return setResult(pd('https://example.org/v/' + id, 'a@href', 'https://example.org/')) }
            function play(flag, url) { return setResult(local({ url: url })) }
        """.trimIndent().toByteArray()
        val inspection = JsPackage.inspect(script, reference.copy(md5 = ""))
        assertEquals(Profile.JS, inspection.profile)
        assertTrue(inspection.jsExecutable)
        assertFalse(inspection.plainExecutable)
        assertTrue(inspection.hostApiReferences.containsAll(listOf("req", "setResult", "pdfa", "pd", "local")))
        val commonJs = JsPackage.inspect("module.exports = {search:function(){return {list:[]};}};".toByteArray(), reference.copy(md5 = ""))
        assertTrue(commonJs.jsExecutable)
        val drpyV2 = JsPackage.inspect("const C = require('crypto-js'); function home() { return fetch('https://example.org/a'); }".toByteArray(), reference.copy(md5 = ""))
        assertTrue(drpyV2.jsExecutable)
        assertFalse(JsPackage.inspect("module.exports = require('native');".toByteArray(), reference.copy(md5 = "")).jsExecutable)
        val forbidden = JsPackage.inspect("var p = require('child_process'); var x = new XMLHttpRequest(); Runtime.exec('id');".toByteArray(), reference.copy(md5 = ""))
        assertFalse(forbidden.jsExecutable)
        assertTrue(forbidden.jsForbiddenReferences.containsAll(listOf("child_process", "XMLHttpRequest", "Runtime.exec")))
        assertTrue(forbidden.summary.contains("禁用宿主能力"))
        val mismatch = "var ok = 1;".toByteArray()
        assertThrows(IllegalArgumentException::class.java) { JsPackage.inspect(mismatch, reference.copy(md5 = "00000000000000000000000000000000")) }
        assertThrows(IllegalArgumentException::class.java) { JsPackage.inspect(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00.toByte()) + "非法".toByteArray(Charsets.UTF_16LE), reference.copy(md5 = "")) }
        assertThrows(IllegalArgumentException::class.java) { JsPackage.inspect(ByteArray(JsPackage.MAX_BYTES + 16), reference.copy(md5 = "")) }
        assertThrows(IllegalArgumentException::class.java) { JsPackage.inspect(byteArrayOf(), reference.copy(md5 = "")) }
    }
    @Test fun playbackAddressPrefixIsNotAWebParseFlag() {
        val direct = ResolvedPlayback.parse("""{"parse":0,"playUrl":"https://cdn.example/media/","url":"owned.mp4","header":{"User-Agent":"owned-agent"}}""", "https://config.example/root.json")
        assertEquals("https://cdn.example/media/owned.mp4", direct.url)
        assertEquals("owned-agent", direct.headers["User-Agent"])
        assertEquals("https://cdn.example/full.mp4", ResolvedPlayback.parse("""{"parse":0,"playUrl":"https://cdn.example/full.mp4","url":""}""", "https://config.example/root.json").url)
        assertEquals("https://config.example/watch?url=opaque", playbackResult("""{"parse":1,"playUrl":"./watch?url=","url":"opaque"}""", "https://config.example/root.json").getString("url"))
        listOf("json:https://parser.example/?url=", "parse:owned", "javascript:", "file:///", "https://user:pass@cdn.example/").forEach { prefix ->
            assertTrue(runCatching { ResolvedPlayback.parse(JSONObject().put("parse", 0).put("playUrl", prefix).put("url", "owned").toString(), "https://config.example/root.json") }.isFailure)
        }
        assertTrue(runCatching { ResolvedPlayback.parse("""{"parse":1,"playUrl":"https://parser.example/?url=","url":"owned"}""", "https://config.example") }.isFailure)
        assertTrue(runCatching { ResolvedPlayback.parse("""{"jx":1,"url":"https://cdn.example/owned.mp4"}""", "https://config.example") }.isFailure)
    }
    @Test fun jsonPlaybackEncodesInputAndScopesPrivateHeadersAtEveryHandoff() {
        val source = Source("owned-json", "JSON", "https://a.example/api", 4, headers = mapOf("Authorization" to "source-private", "User-Agent" to "source-UA"))
        val target = "https://a.example/item?a=1&b=two +#中文"
        val input = JSONObject().put("parse", 1).put("playUrl", "json:https://b.example/json?url=").put("url", target)
            .put("header", JSONObject().put("Authorization", "player-private").put("Cookie", "owned=private").put("User-Agent", "player-UA"))
        val request = JsonPlayback.request(source, input.toString(), source.url)
        assertEquals(target, java.net.URLDecoder.decode(request.url.substringAfter("?url="), "UTF-8"))
        assertFalse(request.headers.containsKey("authorization")); assertFalse(request.headers.containsKey("cookie")); assertEquals("player-UA", request.headers["user-agent"])
        val same = JsonPlayback.request(source, input.put("playUrl", "json:https://a.example/json?url=").toString(), source.url)
        assertEquals("player-private", same.headers["authorization"]); assertEquals("owned=private", same.headers["cookie"])
        assertEquals(mapOf("User-Agent" to "source-UA"), SourceHttpRedirects.playbackHeaders(source, "https://b.example/media.mp4"))
        listOf(input.put("parse", 0).toString(), input.put("parse", 1).put("jx", 1).toString()).forEach { text ->
            assertTrue(runCatching { JsonPlayback.request(source, text, source.url) }.isFailure)
        }
    }
    @Test fun jsonPlaybackUnwrapsDataResolvesFinalBaseAndRejectsTasksAndHeaderInjection() {
        val source = Source("owned-json", "JSON", "https://a.example/api", 4)
        val input = """{"parse":1,"playUrl":"json:https://b.example/json?url=","url":"https://a.example/watch","header":{"Authorization":"player-private"}}"""
        val request = JsonPlayback.request(source, input, source.url)
        val wrapped = """{"user-agent":"root-UA","referer":"https://a.example/","mime":"application/vnd.apple.mpegurl","data":{"url":"./media/list.m3u8","header":"{\"User-Agent\":\"media-UA\"}","freedeskLease":"00000000-0000-0000-0000-000000000000"}}"""
        val result = JsonPlayback.result(wrapped, "https://b.example/redirected/reply", request)
        assertEquals("https://b.example/redirected/media/list.m3u8", result.url); assertEquals("media-UA", result.headers["user-agent"])
        assertEquals("application/x-mpegURL", result.mime); assertEquals("", result.lease); assertFalse(result.headers.containsKey("authorization"))
        assertEquals("video/mp4", JsonPlayback.result("""{"mimeType":"application/x-mpegURL","data":{"url":"https://b.example/video.mp4","mime":"video/mp4"}}""", "https://b.example/reply", request).mime)
        assertEquals("video/mp4", JsonPlayback.result("""{"mimeType":"application/x-mpegURL","data":{"url":"https://b.example/video.mp4","mimeType":null,"mime":"video/mp4"}}""", "https://b.example/reply", request).mime)
        assertEquals("player-private", JsonPlayback.result("""{"url":"https://a.example/media.mp4"}""", "https://b.example/reply", request).headers["authorization"])
        listOf("""{"parse":1,"data":{"url":"https://a.example/page"}}""", """{"url":"file:///owned"}""",
            """{"url":"https://a.example/v.mp4","referer":"bad\r\nInjected: owned"}""", """{"data":[]} """).forEach { text ->
            assertTrue(runCatching { JsonPlayback.result(text, "https://b.example/reply", request) }.isFailure)
        }
    }
    @Test fun repositoryParserDefinitionsResolveBaseKeepUnsupportedAndRejectAmbiguousNames() {
        val definitions = playbackParserDefinitions("""{"parses":[{"name":"网页","type":0,"url":""},{"name":"JSON","type":1,"url":"./json?url="},{"name":"扩展","type":2,"url":"JavaClass"}]}""", "https://root.example/config/main.json")
        assertEquals("https://root.example/config/json?url=", definitions[1].url)
        assertTrue(definitions[2].issue.isNotBlank()); assertTrue(definitions[0].issue.isBlank())
        listOf("""{"parses":{}}""", """{"parses":[{"name":"same"},{"name":"same"}]}""").forEach { text ->
            assertTrue(runCatching { playbackParserDefinitions(text, "https://root.example/") }.isFailure)
        }
    }
    @Test fun jsonTaskCanHandOffToExplicitWebButCannotRecurseOrPublishParserCredentials() {
        val source = Source("s", "s", "https://api.example/api", 4)
        val request = JsonPlayback.request(source, """{"parse":1,"playUrl":"json:https://parser.example/json?url=","url":"https://media.example/watch","header":{"Authorization":"media-private","User-Agent":"original-UA"}}""", source.url, mapOf("authorization" to "parser-private"))
        val task = JsonPlayback.task("""{"data":{"parse":1,"url":"../page","header":{"User-Agent":"web-UA"}},"mimeType":"video/mp4"}""", "https://page.example/folder/reply", request, allowWeb = true)
        assertEquals("https://page.example/page", task.getString("url")); assertEquals(1, task.getInt("parse")); assertEquals("web-UA", task.getJSONObject("header").getString("user-agent"))
        assertFalse(task.toString().contains("private")); assertFalse(task.has("playUrl")); assertFalse(task.has("mimeType"))
        assertTrue(runCatching { JsonPlayback.task("""{"parse":1,"url":"https://page.example/","header":{"X-Token":"private"}}""", source.url, request, allowWeb = true) }.isFailure)
        assertTrue(runCatching { JsonPlayback.result(task.toString(), "https://page.example/", request) }.isFailure)
        for (bad in listOf("""{"parse":1,"playUrl":"json:https://parser.example/next?url=","url":"owned"}""", """{"parse":1,"playUrl":"parse:other","url":"owned"}""", """{"parse":1,"jx":1,"url":"https://page.example/"}""")) {
            assertTrue(runCatching { JsonPlayback.task(bad, "https://page.example/", request, allowWeb = true) }.isFailure)
        }
    }
    @Test fun webTasksStayExplicitAndSupportedPrivateHeadersAreDeclared() {
        assertNull(WebPlayback.request("""{"parse":0,"url":"https://media.example/a.mp4"}""", "https://page.example/"))
        val request = WebPlayback.request("""{"parse":1,"url":"watch","header":{"User-Agent":"owned-player"}}""", "https://page.example/base/", mapOf("user-agent" to "owned-parser"))!!
        assertEquals("https://page.example/base/watch", request.url); assertEquals("owned-parser", request.userAgent)
        assertEquals("owned=fake", WebPlayback.request("""{"parse":1,"url":"https://page.example/watch","header":{"Cookie":"owned=fake"}}""", "https://page.example/")!!.headers["cookie"])
        assertTrue(runCatching { WebPlayback.request("""{"parse":1,"url":"https://page.example/watch","header":{"X-Token":"private"}}""", "https://page.example/") }.isFailure)
        val parsers = playbackParserDefinitions("""{"parses":[{"name":"UA","type":0,"url":"https://page.example/","ext":{"header":{"User-Agent":"owned"}}},{"name":"secret","type":0,"url":"https://page.example/","ext":{"header":{"Authorization":"private"}}}]}""", "https://page.example/")
        assertTrue(parsers[0].issue.isBlank()); assertTrue(parsers[1].issue.isBlank())
    }
    @Test fun publicWebHeadersNormalizeReferencesAndOriginsWithoutAcceptingCustomOrControlCharacters() {
        val result = WebPlayback.request("""{"parse":1,"url":"https://page.example/folder/watch","header":{"Referer":"../home#fragment","Origin":"https://PAGE.example:443/","Accept":"video/*","User-Agent":"owned"}}""", "https://page.example/")!!
        assertEquals("https://page.example/home", result.headers["referer"]); assertEquals("https://page.example", result.headers["origin"]); assertEquals("video/*", result.headers["accept"])
        for (origin in listOf("https://page.example/path", "https://page.example/?token=private", "https://user:pass@page.example/")) assertTrue(runCatching { WebPlayback.normalizeHeaders(mapOf("origin" to origin), result.url) }.isFailure)
        assertEquals("null", WebPlayback.normalizeHeaders(mapOf("origin" to "null"), result.url)["origin"])
        for (key in listOf("host", "x-token")) assertTrue(runCatching { WebPlayback.normalizeHeaders(mapOf(key to "private"), result.url) }.isFailure)
        for (key in listOf("authorization", "cookie")) assertTrue(runCatching { WebPlayback.normalizeHeaders(mapOf(key to "owned\r\nX-Token: fake"), result.url) }.isFailure)
        assertTrue(runCatching { WebPlayback.normalizeHeaders(mapOf("accept" to "video/*\r\nX-Token: private"), result.url) }.isFailure)
    }
    @Test fun webPrivateContextUsesExactOriginAndRevocationNeverRestoresOnReturn() {
        val values = mapOf("authorization" to "Bearer owned-fake", "cookie" to "owned=fake", "referer" to "https://a.example/home")
        val context = WebHeaderContext("https://a.example/start", values)
        assertEquals(values, context.forUrl("https://A.example:443/video.mp4"))
        for (url in listOf("http://a.example/video.mp4", "https://a.example:444/video.mp4", "https://b.example/video.mp4")) {
            assertEquals(mapOf("referer" to values.getValue("referer")), context.forUrl(url))
        }
        assertFalse(context.browserHeaders().keys.any { it in setOf("authorization", "cookie") })
        context.observeMainFrame("https://a.example:443/next"); assertEquals(values, context.forUrl("https://a.example/video.mp4"))
        context.observeMainFrame("https://a.example:444/other"); context.observeMainFrame("https://a.example/return")
        assertEquals(mapOf("referer" to values.getValue("referer")), context.forUrl("https://a.example/video.mp4"))
        assertEquals(values, WebHeaderContext("https://a.example/start", values).forUrl("https://a.example/video.mp4"))
    }
    @Test fun parserCredentialsBelongToEndpointAndInvalidHeaderDefinitionsStayUnusable() {
        val defs = playbackParserDefinitions("""{"parses":[{"name":"valid","type":1,"url":"https://parser.example/?url=","ext":{"header":{"X-Token":"owned-parser","Authorization":"parser-private"}}},{"name":"bad","type":1,"url":"https://parser.example/","ext":{"header":{"Host":"other.example"}}},{"name":"wrong","type":1,"url":"https://parser.example/","ext":{"header":"not-an-object"}}]}""", "https://root.example/")
        assertEquals("owned-parser", defs[0].headers["x-token"]); assertTrue(defs[1].issue.isNotBlank()); assertTrue(defs[2].issue.isNotBlank())
        val source = Source("s", "s", "https://root.example/api", 4)
        val request = JsonPlayback.request(source, """{"parse":1,"playUrl":"json:https://parser.example/?url=","url":"https://root.example/watch"}""", source.url, defs[0].headers)
        assertEquals("parser-private", request.headers["authorization"])
        assertFalse(JsonPlayback.result("""{"url":"https://media.example/video.mp4"}""", request.url, request).headers.containsKey("authorization"))
    }

    @Test fun boundedCatalogPageCacheIsKeyedBySourceDigestFiltersAndExpires() {
        var now = 10_000L
        val cache = CatalogPageCache(clock = { now }, maxPages = 3, maxItems = 10, ttlMs = 1_000)
        val source = Source("cache-source", "缓存来源", "https://example.org/api", 4)
        val filters = mapOf("area" to "cn", "year" to "2026")
        val page = CatalogPage(listOf(Category("1", "电影")),
            listOf(Media("cached-1", source.id, "1", "缓存影片")), 1, 3)
        cache.put(source, "1", 1, filters, page)
        assertEquals(page, cache.get(source, "1", 1, filters))
        assertNull(cache.get(source, "1", 1, mapOf("area" to "jp")))
        assertNull(cache.get(source.copy(configBase = "https://other.example/"), "1", 1, filters))
        assertNull(cache.get(Source("live", "直播", "https://example.org/live.m3u", -1), "", 1))
        assertNull(cache.get(source.copy(kind = 3), "1", 1, filters))
        now += 1_001
        assertNull(cache.get(source, "1", 1, filters))
    }

    @Test fun boundedCatalogPageCacheEvictsOldestPagesAndEnforcesItemBudget() {
        var now = 1L
        val cache = CatalogPageCache(clock = { now }, maxPages = 2, maxItems = 2, ttlMs = 10_000)
        val source = Source("lru-source", "缓存来源", "https://example.org/api", 4)
        fun page(id: String) = CatalogPage(emptyList(), listOf(Media(id, source.id, id, id)), 1, 1)
        cache.put(source, "a", 1, emptyMap(), page("a"))
        cache.put(source, "b", 1, emptyMap(), page("b"))
        cache.get(source, "a", 1)
        cache.put(source, "c", 1, emptyMap(), page("c"))
        assertNotNull(cache.get(source, "a", 1))
        assertNull(cache.get(source, "b", 1))
        assertNotNull(cache.get(source, "c", 1))
    }
}

