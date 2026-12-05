package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

/** Recorded user root is inspected/extracted only: no class loading, JNI or initialization. */
class NewwexNativePreparationDeviceTest {
    @Test fun recordedProtectedRootPreparesItsActualAbiWithoutApprovingOrExecutingIt() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val bytes = instrumentation.context.assets.open("research/newwex-root-612.jar").use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("3fc5cfd4cb2d9eaa30dc7e0da13aaf4cdfc27a6e4d3df2e42560258441cc57ff", digest)
        val reference = RuntimeReference("https://example.org/recorded-newwex.jar", "", "com.github.catvod.spider.NewDouBanGuard")
        val inspection = RuntimePackage.inspect(bytes, reference)
        assertTrue(inspection.siteClassFound)
        assertTrue(inspection.protectedPayload)
        assertTrue(inspection.protectedDexExecutable)
        assertFalse(Source("owned-unapproved-newwex", "未批准", "csp_NewDouBanGuard", 3,
            spider = ProtectedDexProfiles.RUNTIME_URL, siteKey = "Douban").runtimeApproved)
        val abi = NativeRuntimeFiles.processAbis().first()
        val pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
        val supported = inspection.nativeLibraries.filter { it.abi == abi }
        assertTrue(supported.isNotEmpty())
        assertTrue(supported.none { it.aligned16kb })
        val proof = JSONObject().put("rootSha256", digest).put("abi", abi).put("pageSize", pageSize)
            .put("recordedSnapshot", true).put("classesLoaded", false).put("jniExecuted", false)
            .put("sourceApproved", false).put("protectedRootExecutable", inspection.executable)
        if (pageSize == 4096L) {
            val files = NativeRuntimeFiles(context)
            val directory = files.prepare(bytes, digest, reference, abi)
            try {
                assertEquals(directory, files.prepare(bytes, digest, reference, abi))
                assertEquals(supported.size, directory.listFiles()!!.size)
                directory.listFiles()!!.forEach { file ->
                    assertFalse(file.canWrite())
                    assertTrue(NativeElf.inspect(file.readBytes()).supportsPageSize(pageSize))
                }
                proof.put("prepared", true).put("cacheReverified", true)
            } finally {
                directory.listFiles().orEmpty().forEach { it.delete() }
                directory.delete(); directory.parentFile?.delete()
            }
        } else {
            assertTrue(runCatching { NativeRuntimeFiles(context).prepare(bytes, digest, reference, abi) }.isFailure)
            proof.put("prepared", false).put("incompatibleAlignmentRejected", true)
        }
        java.io.File(context.filesDir, "newwex-native-preparation.json").writeText(proof.toString(2))
    }
}
