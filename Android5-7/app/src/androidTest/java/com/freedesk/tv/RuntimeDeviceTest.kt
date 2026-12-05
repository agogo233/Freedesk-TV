package com.freedesk.tv

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RuntimeDeviceTest {
    @Test fun ownInstalledDexHasKnownTestClassAndRejectsMissingClass() {
        val context = InstrumentationRegistry.getInstrumentation().context
        // APK resource counts exceed the runtime archive budget. Package only our
        // actual DEX entries, as a CatVod runtime does, without loosening that limit.
        val output = java.io.ByteArrayOutputStream()
        java.util.zip.ZipFile(context.applicationInfo.sourceDir).use { apk ->
            java.util.zip.ZipOutputStream(output).use { zip ->
                apk.entries().asSequence().filter { it.name.endsWith(".dex") }.forEach { entry ->
                    zip.putNextEntry(java.util.zip.ZipEntry(entry.name))
                    apk.getInputStream(entry).use { it.copyTo(zip) }; zip.closeEntry()
                }
            }
        }
        val bytes = output.toByteArray()
        val reference = RuntimeReference("https://example.org/own.apk", "", "com.freedesk.tv.RuntimeDeviceTest")
        val inspected = RuntimePackage.inspect(bytes, reference)
        assertTrue(inspected.siteClassFound)
        assertTrue(inspected.classCount > 100)
        assertFalse(RuntimePackage.inspect(bytes, reference.copy(className = "com.freedesk.tv.AbsentFixtureClass")).siteClassFound)
    }

    @Test fun userRuntimePackagesAreInspectedWithoutExecution() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = CatalogRepository()
        val urls = listOf("https://example.org/sample-a.json", "https://example.org/sample-c.json")
        val results = JSONArray()
        val report = File(context.filesDir, "runtime-preflight.json")
        fun save() { report.writeText(JSONObject().put("checkedAt", System.currentTimeMillis()).put("codeExecuted", false)
            .put("scope", "One representative site class per unique declared runtime; no Spider methods called")
            .put("results", results).toString(2)) }
        for (url in urls) {
            val sources = CatalogParser.import(repository.fetch(url), url).sources.filter { it.kind == 3 }
            for ((jar, group) in sources.groupBy { it.spider }) {
                val source = group.first()
                val row = JSONObject().put("profile", url).put("jar", jar).put("sitesUsingPackage", group.size)
                    .put("representativeSite", source.name)
                results.put(row)
                try {
                    val reference = RuntimeReference.from(source)
                    val bytes = repository.fetchRuntime(source, reference).bytes
                    val result = RuntimePackage.inspect(bytes, reference)
                    row.put("status", "structurally-readable").put("sha256", result.sha256).put("md5Checked", result.md5Checked)
                        .put("className", reference.className).put("siteClassFound", result.siteClassFound)
                        .put("dexCount", result.dexCount).put("classCount", result.classCount)
                        .put("nativeAbis", JSONArray(result.nativeAbis)).put("protectedPayload", result.protectedPayload)
                        .put("codeLoading", result.codeLoading).put("processExecution", result.processExecution).put("plainExecutable", result.plainExecutable)
                        .put("summary", result.summary)
                } catch (e: Exception) { row.put("status", "failed").put("error", "${e.javaClass.simpleName}: ${e.message}".take(300)) }
                save()
            }
        }
        assertTrue("Second-profile runtime package must be inspected; inspect runtime-preflight.json", (0 until results.length()).any {
            val row = results.getJSONObject(it)
            row.getString("profile") == urls[0] && row.optBoolean("md5Checked") && row.optBoolean("siteClassFound")
        })
    }
}
