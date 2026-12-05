package com.freedesk.tv

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import dalvik.system.DexClassLoader
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class NativeRuntimeFilesDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val reference = RuntimeReference("https://example.org/owned-native.jar", "", "com.github.catvod.spider.FreedeskNativeFixture")
    private fun bytes() = instrumentation.context.assets.open("owned-native-runtime.jar").use { it.readBytes() }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun ownedNativeLibraryLoadsAfterVerifiedReadOnlyAbiPreparationAndRejectsCacheTampering() {
        val bytes = bytes(); val digest = hash(bytes)
        val abi = NativeRuntimeFiles.processAbis().first()
        val files = NativeRuntimeFiles(context)
        val directory = files.prepare(bytes, digest, reference, abi)
        val library = File(directory, "libfreedesk_owned_native.so")
        val original = library.readBytes()
        val archive = File(context.codeCacheDir, "owned-native-${java.util.UUID.randomUUID()}.jar")
        val held = File(directory.parentFile, "owned-held-${java.util.UUID.randomUUID()}")
        val outside = File(context.cacheDir, "owned-outside-${java.util.UUID.randomUUID()}").apply { mkdir() }
        val marker = File(outside, "owned-marker").apply { writeText("preserve") }
        try {
            assertFalse(library.canWrite())
            assertEquals(directory, files.prepare(bytes, digest, reference, abi))
            library.setWritable(true); library.writeText("owned tampered bytes")
            assertTrue(runCatching { files.prepare(bytes, digest, reference, abi) }.isFailure)
            assertEquals("owned tampered bytes", library.readText())
            library.writeBytes(original); assertTrue(library.setReadOnly())
            assertTrue(directory.renameTo(held))
            try {
                android.system.Os.symlink(outside.absolutePath, directory.absolutePath)
                assertTrue(runCatching { files.prepare(bytes, digest, reference, abi) }.isFailure)
                assertEquals("preserve", marker.readText())
            } finally {
                directory.delete(); assertTrue(held.renameTo(directory))
            }
            files.prepare(bytes, digest, reference, abi)
            FileOutputStream(archive).use { output -> assertTrue(archive.setReadOnly()); output.write(bytes); output.fd.sync() }
            val loader = DexClassLoader(archive.absolutePath, context.codeCacheDir.absolutePath, directory.absolutePath, context.classLoader)
            val type = loader.loadClass(reference.className)
            assertSame(loader, type.classLoader)
            repeat(2) { assertEquals(42, type.getMethod("nativeValue").invoke(null)) }
            val inspection = RuntimePackage.inspect(bytes, reference)
            assertFalse("Native preparation must not silently enable the plain profile", inspection.plainExecutable)
            File(context.filesDir, "native-preparation-jni.json").writeText(JSONObject().put("status", "passed")
                .put("abi", abi).put("api", Build.VERSION.SDK_INT).put("process64Bit", android.os.Process.is64Bit())
                .put("archiveSha256", digest).put("realJniResult", 42).put("repeatJniCall", true)
                .put("readonlyCache", true).put("tamperedCacheRejectedWithoutOverwrite", true).put("symlinkRejected", true)
                .put("thirdPartyPackagesExecuted", 0).put("generatedAtMs", System.currentTimeMillis()).toString(2))
        } finally {
            archive.delete(); marker.delete(); outside.delete()
            if (held.isDirectory) { directory.delete(); held.renameTo(directory) }
            directory.listFiles().orEmpty().forEach { it.delete() }; directory.delete(); directory.parentFile?.delete()
        }
    }

    @Test fun digestAbiDependencyAndActualPageSizeAreCheckedBeforeLoading() {
        val original = bytes(); val files = NativeRuntimeFiles(context); val abi = NativeRuntimeFiles.processAbis().first()
        assertTrue(runCatching { files.prepare(original, "0".repeat(64), reference, abi) }.isFailure)
        assertTrue(runCatching { files.prepare(original, hash(original), reference, "unknown-abi") }.isFailure)
        val unresolved = rewrite(original) { entry, data ->
            if (entry == "lib/$abi/libfreedesk_owned_native.so") data.toString(Charsets.ISO_8859_1)
                .replace("libc.so", "badc.so").toByteArray(Charsets.ISO_8859_1) else data
        }
        assertTrue(RuntimePackage.inspect(unresolved, reference).nativeLibraries.any { "badc.so" in it.needed })
        assertTrue(runCatching { files.prepare(unresolved, hash(unresolved), reference, abi) }.isFailure)
        val fourKiB = rewrite(original) { entry, data ->
            if (entry != "lib/$abi/libfreedesk_owned_native.so") data else data.copyOf().apply {
                val buffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN); val wide = this[4] == 2.toByte()
                val offset = if (wide) buffer.getLong(32).toInt() else buffer.getInt(28)
                val stride = buffer.getShort(if (wide) 54 else 42).toInt() and 0xffff
                val count = buffer.getShort(if (wide) 56 else 44).toInt() and 0xffff
                repeat(count) { index -> val at = offset + stride * index
                    if (buffer.getInt(at) == 1) { if (wide) buffer.putLong(at + 48, 4096) else buffer.putInt(at + 28, 4096) }
                }
            }
        }
        assertTrue(RuntimePackage.inspect(fourKiB, reference).nativeLibraries.any { it.abi == abi && !it.aligned16kb })
        val pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
        var jniResult: Any? = null
        if (pageSize == 4096L) {
            val directory = files.prepare(fourKiB, hash(fourKiB), reference, abi)
            val archive = File(context.codeCacheDir, "owned-four-kib-${java.util.UUID.randomUUID()}.jar")
            try {
                FileOutputStream(archive).use { output -> assertTrue(archive.setReadOnly()); output.write(fourKiB); output.fd.sync() }
                val loader = DexClassLoader(archive.absolutePath, context.codeCacheDir.absolutePath, directory.absolutePath, context.classLoader)
                val type = loader.loadClass(reference.className)
                assertSame(loader, type.classLoader)
                jniResult = type.getMethod("nativeValue").invoke(null)
                assertEquals(42, jniResult)
                assertEquals(directory, files.prepare(fourKiB, hash(fourKiB), reference, abi))
            } finally {
                archive.delete()
                directory.listFiles().orEmpty().forEach { it.delete() }; directory.delete(); directory.parentFile?.delete()
            }
        } else assertTrue(runCatching { files.prepare(fourKiB, hash(fourKiB), reference, abi) }.isFailure)
        val twoKiB = rewrite(fourKiB) { entry, data ->
            if (entry != "lib/$abi/libfreedesk_owned_native.so") data else data.copyOf().apply {
                val buffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN); val wide = this[4] == 2.toByte()
                val offset = if (wide) buffer.getLong(32).toInt() else buffer.getInt(28)
                val stride = buffer.getShort(if (wide) 54 else 42).toInt() and 0xffff
                val count = buffer.getShort(if (wide) 56 else 44).toInt() and 0xffff
                repeat(count) { index -> val at = offset + stride * index
                    if (buffer.getInt(at) == 1) { if (wide) buffer.putLong(at + 48, 2048) else buffer.putInt(at + 28, 2048) }
                }
            }
        }
        assertTrue(runCatching { files.prepare(twoKiB, hash(twoKiB), reference, abi) }.isFailure)
        File(context.filesDir, "native-preparation-negative.json").writeText(JSONObject().put("status", "passed")
            .put("wrongRootDigestRejected", true).put("wrongAbiRejected", true).put("unresolvedDependencyRejected", true)
            .put("processPageSize", pageSize).put("fourKiBAccepted", pageSize == 4096L).put("fourKiBJniResult", jniResult)
            .put("belowPageAlignmentRejected", true).put("thirdPartyCodeExecuted", false).put("generatedAtMs", System.currentTimeMillis()).toString(2))
    }

    @Test fun protectedPayloadIdentityIsBoundToActualEntryBytesWithoutUnpackingOrExecution() {
        val bytes = bytes(); val payload = "owned opaque bytes; no executable code".toByteArray()
        val archive = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { output ->
                ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
                    while (true) { val entry = input.nextEntry ?: break
                        output.putNextEntry(ZipEntry(entry.name)); input.copyTo(output); output.closeEntry()
                    }
                }
                output.putNextEntry(ZipEntry("assets/owned.guard")); output.write(payload); output.closeEntry()
            }
        }.toByteArray()
        val inspection = RuntimePackage.inspect(archive, reference)
        assertEquals(ProtectedPayloadInfo("assets/owned.guard", payload.size, hash(payload)), inspection.protectedPayloads.single())
        assertTrue(inspection.protectedPayload); assertFalse(inspection.plainExecutable)
        assertTrue(runCatching { RuntimeArtifacts(context).stage(Source("owned-protected-negative", "自有载荷", "csp_FreedeskNativeFixture", 3,
            spider = reference.url), archive) }.isFailure)
    }

    private fun rewrite(bytes: ByteArray, change: (String, ByteArray) -> ByteArray): ByteArray = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { output -> ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                output.putNextEntry(ZipEntry(entry.name)); output.write(change(entry.name, input.readBytes())); output.closeEntry()
            }
        } }
    }.toByteArray()
}
