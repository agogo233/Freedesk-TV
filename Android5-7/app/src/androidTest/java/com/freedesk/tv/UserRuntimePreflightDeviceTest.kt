package com.freedesk.tv

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/** Explicitly opt-in network audit. No approval, staging, class loading or source execution. */
class UserRuntimePreflightDeviceTest {
    @Test fun inspectUserConfigurationsWithoutExecutingRuntimes() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("userRuntimeAudit") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = CatalogRepository(context)
        val configs = JSONArray(); val downloads = linkedMapOf<String, Result<CatalogRepository.Response>>()
        val report = JSONObject().put("codeExecuted", false).put("device", Build.MODEL).put("api", Build.VERSION.SDK_INT)
            .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList())).put("configs", configs)
        var completed = 0
        val requested = InstrumentationRegistry.getArguments().getString("userRuntimeUrl")
        val urls = if (requested.isNullOrBlank()) listOf("https://example.org/sample-a.json", "https://example.org/sample-c.json")
            else listOf(CatalogParser.httpUrl(requested))
        try {
            for (url in urls) {
                val config = JSONObject().put("url", url); configs.put(config)
                try {
                    val response = repository.fetchResponse(url, 4 * 1024 * 1024)
                    val sources = CatalogParser.import(response.text, url, response.url).sources.filter { it.kind == 3 }
                    assertTrue(sources.isNotEmpty())
                    config.put("sha256", sha(response.bytes)).put("dynamicSites", sources.size)
                    val rows = JSONArray(); config.put("sites", rows)
                    for (source in sources) {
                        val row = JSONObject().put("siteKey", source.siteKey).put("api", source.url); rows.put(row)
                        try {
                            val reference = RuntimeReference.from(source)
                            val requestKey = reference.url + "\n" + source.headers.toSortedMap().toString() + "\n" + reference.profile.name
                            val downloaded = downloads.getOrPut(requestKey) { runCatching { repository.fetchRuntime(source, reference) } }.getOrThrow()
                            row.put("runtimeUrl", reference.url).put("runtimeSha256", sha(downloaded.bytes))
                            val inspection = when (reference.profile) {
                                Profile.DEX -> RuntimePackage.inspect(downloaded.bytes, reference)
                                Profile.JS -> JsPackage.inspect(downloaded.bytes, reference)
                            }
                            row.put("status", "inspected").put("siteClassFound", inspection.siteClassFound)
                                .put("profile", inspection.profile.name).put("md5Checked", inspection.md5Checked).put("executableProfileAccepted", inspection.executable)
                                .put("plainProfileAccepted", inspection.plainExecutable).put("protectedPayload", inspection.protectedPayload)
                                .put("codeLoading", inspection.codeLoading).put("processExecution", inspection.processExecution)
                                .put("dexLoading", inspection.dexLoading).put("nativeLoading", inspection.nativeLoading)
                                .put("unpackagedNativeLoading", inspection.unpackagedNativeLoading)
                                .put("restrictedDexProfile", inspection.restrictedDexProfile)
                                .put("protectedPayloads", JSONArray(inspection.protectedPayloads.map { payload -> JSONObject()
                                    .put("entry", payload.entry).put("bytes", payload.bytes).put("sha256", payload.sha256) }))
                                .put("nativeLibraries", JSONArray(inspection.nativeLibraries.map { library -> JSONObject()
                                    .put("entry", library.entry).put("abi", library.abi).put("sha256", library.sha256)
                                    .put("loadSegmentsAligned16kb", library.aligned16kb)
                                    .put("soname", library.soname).put("needed", JSONArray(library.needed)) }))
                                .put("nativeDependencies", JSONArray(inspection.nativeDependencies.map { dependency -> JSONObject()
                                    .put("library", dependency.library).put("abi", dependency.abi).put("needed", dependency.needed)
                                    .put("packagedEntry", dependency.packagedEntry).put("packagedSha256", dependency.packagedSha256) }))
                        } catch (failure: Exception) {
                            row.put("status", "preflight_failed").put("error", failure.message?.take(240).orEmpty())
                        }
                    }
                    completed++
                } catch (failure: Exception) { config.put("error", failure.message?.take(240).orEmpty()) }
            }
        } finally {
            report.put("generatedAtMs", System.currentTimeMillis()).put("completedConfigurations", completed).put("uniqueRuntimeRequests", downloads.size)
            File(context.filesDir, "user-runtime-preflight.json").writeText(report.toString(2))
        }
        assertEquals("All requested configurations must be fetched and audited", urls.size, completed)
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
