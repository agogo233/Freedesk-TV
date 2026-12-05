package com.freedesk.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class SourceConfigurationTest {
    @Test fun pinnedCurrentProtectedPackageKeepsApprovalSeparateAndRejectsRewrittenKeys() {
        val path = System.getenv("FREEDESK_REVIEWED_RUNTIME_FILE")
        assumeTrue(!path.isNullOrBlank())
        val source = Source("owned", "owned", "csp_AiNewGuanYingGuard", 3,
            spider = ProtectedDexProfiles.CURRENT_URL, siteKey = "AiNewGuanYing")
        val inspection = RuntimePackage.inspect(File(path!!).readBytes(), RuntimeReference.from(source))
        assertEquals(ProtectedDexProfiles.CURRENT_SHA, inspection.sha256)
        assertEquals(ProtectedDexProfiles.CURRENT, inspection.protectedDexProfile)
        assertTrue(inspection.protectedDexExecutable)
        ProtectedDexProfiles.validate(source, inspection)
        assertFalse(source.runtimeApproved)
        assertThrows(IllegalArgumentException::class.java) {
            ProtectedDexProfiles.validate(source.copy(siteKey = "merged_01_AiNewGuanYing"), inspection)
        }
        assertFalse(inspection.copy(sha256 = "0".repeat(64)).protectedDexExecutable)
        assertFalse(inspection.copy(protectedPayloads = emptyList()).protectedDexExecutable)
    }
    @Test fun repairedMergedConfigurationPreservesAllStoredIdsAndSixtyHighResolutionLabels() {
        val path = System.getenv("FREEDESK_MERGED_CONFIG")
        assumeTrue(!path.isNullOrBlank())
        val parsed = CatalogParser.import(File(path!!).readText(), "content://local/merged").sources
        assertEquals(391, parsed.size)
        val source = parsed.single { it.url == "csp_AiNewGuanYingGuard" }
        assertEquals("AiNewGuanYing", source.siteKey)
        assertEquals(stableId("content://local/merged", "merged_01_AiNewGuanYing"), source.id)
        assertFalse(source.runtimeApproved)
    }

    @Test fun mergedConfigRestoresPluginKeyAndRelativeBaseWithoutChangingStoredId() {
        val site = JSONObject().put("key", "merged_01_AiNewGuanYing").put("type", 3)
            .put("api", "csp_AiNewGuanYingGuard").put("jar", "./plugin.jar").put("ext", "./settings.json")
            .put("_freedesk", JSONObject().put("schemaVersion", 1).put("originalSiteKey", "AiNewGuanYing")
                .put("configBase", "https://example.org/original/config.json").put("flags", JSONArray(listOf("owned"))))
        val raw = JSONObject().put("sites", JSONArray().put(site)).toString()
        val source = CatalogParser.import(raw, "content://local/merged").sources.single()
        assertEquals(stableId("content://local/merged", "merged_01_AiNewGuanYing"), source.id)
        assertEquals("AiNewGuanYing", source.siteKey)
        assertEquals("https://example.org/original/config.json", source.configBase)
        assertEquals(listOf("owned"), source.vipFlags)
        assertEquals("https://example.org/original/plugin.jar", RuntimeReference.from(source).url)
        assertFalse(source.runtimeApproved)
    }
    @Test fun repeatedPluginKeysFromDifferentOriginsKeepSeparateStoredIdentities() {
        val sites = JSONArray()
        for (index in 1..2) sites.put(JSONObject().put("key", "merged_0${index}_same").put("api", "./api").put("type", 1)
            .put("_freedesk", JSONObject().put("schemaVersion", 1).put("originalSiteKey", "same")
                .put("configBase", "https://host${index}.example.org/config.json")))
        val result = CatalogParser.import(JSONObject().put("sites", sites).toString(), "content://local/merged").sources
        assertEquals(2, result.size)
        assertEquals(2, result.map { it.id }.toSet().size)
        assertTrue(result.all { it.siteKey == "same" })
        assertEquals("https://host1.example.org/api", result[0].url)
        assertEquals("https://host2.example.org/api", result[1].url)
    }
    @Test fun arbitraryLegacyKeysAreNotRewrittenAndInvalidMetadataIsRejected() {
        val legacy = """{"sites":[{"key":"merged_01_real-key","api":"https://example.org/api","type":1}]}"""
        assertEquals("merged_01_real-key", CatalogParser.import(legacy, "https://example.org/config").sources.single().siteKey)
        val broken = JSONObject(legacy)
        broken.getJSONArray("sites").getJSONObject(0).put("_freedesk", JSONObject().put("schemaVersion", 2))
        assertThrows(IllegalArgumentException::class.java) { CatalogParser.import(broken.toString(), "https://example.org/config") }
    }

    @Test fun stableIdentitiesMatchLegacyFormatterForEmptyUnicodeAndBoundaryBytes() {
        for (parts in listOf(emptyArray<String>(), arrayOf(""), arrayOf("源", "影片", "\u0000"), arrayOf("a", "bc"), arrayOf("ab", "c"))) {
            val legacy = java.security.MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray())
                .joinToString("") { "%02x".format(it) }
            assertEquals(legacy, stableId(*parts))
        }
    }
    @Test fun commentsBeforeRootAndBetweenFieldsDoNotHideSitesOrCorruptUrls() {
        val raw = "\uFEFF// leading comment\n/* source */ {\"sites\":[{\"key\":\"owned\",\"type\":1,/* inline */\"api\":\"https://example.com/api?x=//&y=/*ok*/\",}],} // end"
        val imported = CatalogParser.import(raw, "https://example.com/config.json")
        assertEquals(1, imported.sources.size)
        assertEquals("https://example.com/api?x=//&y=/*ok*/", imported.sources.single().url)
    }

    @Test fun escapedQuotesAndBackslashesRemainUnchanged() {
        val raw = """{"value":"quote: \" slash: \\ // literal /* literal */"} // comment"""
        assertEquals("quote: \" slash: \\ // literal /* literal */", JSONObject(configWithoutComments(raw)).getString("value"))
    }

    @Test fun unterminatedCommentIsRejectedAndM3uUrlsStayIntact() {
        assertThrows(IllegalArgumentException::class.java) { configWithoutComments("/* unfinished") }
        val raw = "#EXTM3U\n#EXTINF:-1,Test\nhttps://example.com/live//stream.m3u8"
        assertEquals(1, CatalogParser.import(raw, "https://example.com/channels.m3u").sources.size)
    }

    /** Optional live probe; isolated from deterministic regression tests by an explicit env var. */
    @Test fun downloadedConfigurationsUseTheActualAndroidImportParser() {
        val directory = System.getenv("FREEDESK_SOURCE_PROBE_DIR")
        assumeTrue(!directory.isNullOrBlank())
        val root = File(directory!!)
        val manifest = JSONObject(File(root, "nine-source-probe.json").readText())
        val rows = manifest.getJSONArray("results")
        val output = JSONArray()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val result = JSONObject().put("name", row.getString("name")).put("url", row.getString("url"))
            try {
                require(row.optString("format") == "tvbox") { "HTTP/config probe did not return TVBox data" }
                val text = File(root, "source-snapshots/${row.getString("sha256")}.txt").readText()
                val parsed = CatalogParser.import(text, row.getString("url"), row.getString("final_url"))
                result.put("import", "passed").put("sources", parsed.sources.size).put("warnings", JSONArray(parsed.warnings))
            } catch (failure: Exception) {
                result.put("import", "failed").put("error", failure.message)
            }
            result.put("playback", "not-run")
            output.put(result)
        }
        File(root, "android-parser-results.json").writeText(output.toString(2))
        for (index in 0 until output.length()) assertEquals(output.getJSONObject(index).toString(), "passed", output.getJSONObject(index).getString("import"))
    }
}

