package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipInputStream

class RuntimeArchiveDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    @Test fun ownedDexUsesHostQuickJsJavaAndNativeCallbackInSourceProcess() = runBlocking<Unit> {
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val raw = Source("owned-quickjs-host", "自有 QuickJS 宿主验证", "csp_FreedeskQuickJsFixture", 3,
            spider = "https://example.org/owned-quickjs.jar")
        val bytes = instrumentation.context.assets.open("owned-quickjs-runtime.jar").use { it.readBytes() }
        val artifacts = RuntimeArtifacts(context)
        val inspection = artifacts.stage(raw, bytes)
        val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest,
            runtimeApprovedAt = System.currentTimeMillis())
        app.library.saveSources(listOf(source))
        try {
            repeat(2) {
                val page = CatalogRepository(context).page(source)
                assertEquals("QuickJS宿主", page.categories.single().name)
                assertEquals("JNI:中文", page.media.single().title)
                assertNotEquals(android.os.Process.myPid(), page.media.single().remark.toInt())
            }
            File(context.filesDir, "runtime-quickjs-host.json").writeText(JSONObject().put("status", "passed")
                .put("hostVersion", "3.2.3").put("sourceProcessJavaJniCallback", true).put("contextDestroyedAndRecreated", true)
                .put("externalPackagesExecuted", 0).put("generatedAtMs", System.currentTimeMillis()).toString(2))
        } finally {
            app.sourceRuntime.reset(); app.library.deleteSource(source.id)
            artifacts.file(source.runtimeSha256).delete()
        }
    }
    private fun dex(asset: String): ByteArray = ZipInputStream(instrumentation.context.assets.open(asset)).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: error("Owned fixture has no DEX")
            if (entry.name == "classes.dex") return@use zip.readBytes()
        }
        @Suppress("UNREACHABLE_CODE") ByteArray(0)
    }

    @Test fun ownedRawDexStagesRunsAndStillRejectsCorruptionAndExtraLoading() = runBlocking<Unit> {
        val context = instrumentation.targetContext
        val app = context.applicationContext as FreedeskApplication
        val raw = Source("owned-raw-dex", "自有原始 DEX 验证", "csp_FreedeskFixture", 3,
            spider = "https://example.org/owned.dex",
            siteConfig = JSONObject().put("ext", JSONObject().put("stream", "https://example.org/owned.wav")).toString())
        val bytes = dex("owned-runtime.jar")
        val reference = RuntimeReference.from(raw)
        val inspection = RuntimePackage.inspect(bytes, reference)
        assertTrue(inspection.plainExecutable)
        assertEquals(1, inspection.dexCount)
        assertTrue(runCatching { RuntimePackage.inspect(bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }, reference) }.isFailure)
        assertTrue(runCatching { RuntimePackage.inspect(bytes, reference.copy(md5 = "0".repeat(32), md5IsCacheHint = false)) }.isFailure)
        val hint = RuntimePackage.inspect(bytes, reference.copy(md5 = "0".repeat(32)))
        assertTrue(hint.md5HintMismatch); assertFalse(hint.md5Checked)
        val negative = raw.copy(url = "csp_FreedeskLoaderFixture")
        val restricted = dex("unreviewed-runtime.jar")
        val restrictedInspection = RuntimePackage.inspect(restricted, RuntimeReference.from(negative))
        assertFalse(restrictedInspection.plainExecutable); assertTrue(restrictedInspection.dexLoading)
        assertFalse(restrictedInspection.nativeLoading); assertTrue(restrictedInspection.processExecution)
        assertTrue(runCatching { RuntimeArtifacts(context).stage(negative, restricted) }.isFailure)
        val artifacts = RuntimeArtifacts(context)
        artifacts.stage(raw, bytes)
        val source = raw.copy(runtimeSha256 = inspection.sha256, runtimeConfigDigest = raw.configDigest,
            runtimeApprovedAt = System.currentTimeMillis())
        app.library.saveSources(listOf(source))
        try {
            val repository = CatalogRepository(context)
            assertEquals("自有分类", repository.page(source).categories.single().name)
            assertEquals("搜索:原始DEX:2", repository.page(source, query = "原始DEX", page = 2).media.single().title)
            File(context.filesDir, "runtime-raw-dex.json").writeText(JSONObject().put("status", "passed")
                .put("rawDexExecuted", true).put("checksumAndMd5Rejected", true).put("extraLoadingStillBlocked", true)
                .put("md5RejectionScope", "Explicit strict reference; CatVod config MD5 is a cache hint")
                .put("rawDexCacheHintMismatchVisible", true)
                .put("externalPackagesExecuted", 0).put("generatedAtMs", System.currentTimeMillis()).toString(2))
        } finally {
            app.sourceRuntime.reset()
            app.library.deleteSource(source.id)
            artifacts.file(source.runtimeSha256).delete()
        }
    }

    @Test fun optionalHooksAllowAbsentOverloadButRejectInstanceAndPropagateHookFailure() {
        val loader = javaClass.classLoader!!
        assertNull(optionalSourceHook(loader, "com.freedesk.tv.NoSuchOwnedHook", "proxy", Map::class.java))
        assertNull(optionalSourceHook(loader, OwnedSourceHooks::class.java.name, "proxy", Map::class.java))
        assertTrue(runCatching { optionalSourceHook(loader, OwnedSourceHooks::class.java.name, "instance", Map::class.java) }.isFailure)
        val valid = optionalSourceHook(loader, OwnedSourceHooks::class.java.name, "valid", Map::class.java)!!
        assertEquals("owned", (valid.invoke(null, emptyMap<String, String>()) as Array<*>).single())
        val failing = optionalSourceHook(loader, OwnedSourceHooks::class.java.name, "failing", Map::class.java)!!
        assertTrue(runCatching { failing.invoke(null, emptyMap<String, String>()) }.exceptionOrNull() is java.lang.reflect.InvocationTargetException)
    }
}

class OwnedSourceHooks {
    fun instance(parameters: Map<String, String>) = parameters
    companion object {
        @JvmStatic fun proxy(unrelated: String): Array<Any> = error("Wrong overload must not be called: $unrelated")
        @JvmStatic fun valid(parameters: Map<String, String>): Array<Any> = arrayOf("owned")
        @JvmStatic fun failing(parameters: Map<String, String>): Array<Any> = error("Owned hook failure")
    }
}
