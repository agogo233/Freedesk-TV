package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Live service checks are separate from original local fixture regressions. */
class MusicArtworkOnlineLiveDeviceTest {
    @Test fun documentedArchiveFrontRedirectDecodesInOwnedTemporaryCache() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val cache = File(context.cacheDir, "art-live-cache-${java.util.UUID.randomUUID()}").apply { mkdirs() }
        val isolated = object : android.content.ContextWrapper(context) { override fun getCacheDir() = cache }
        val provider = MusicArtworkOnline(isolated); val previous = provider.enabled()
        val release = ArtworkRelease("99b09d02-9cc9-3fed-8431-f162165a9371", "Official CAA API documented example", "", "", "", "", "")
        val report = JSONObject().put("documentedReleaseId", release.id).put("userLibraryUploaded", false).put("realRecordingAssociationValidated", false)
        try {
            provider.enable(true)
            withTimeout(30000) {
                report.put("stage", "archive-directory")
                val fronts = provider.fronts(release)
                report.put("nativeArchiveDirectoryRedirect", true).put("frontCount", fronts.size)
                assertTrue("The documented example must have a front image", fronts.isNotEmpty())
                report.put("stage", "front-image")
                val image = provider.preview(release, fronts.first())
                assertTrue(image.file.length() in 1..5L * 1024 * 1024)
                report.put("nativeArchiveRedirectAndBitmapDecode", true).put("imageId", image.front.id).put("imageSha256", image.digest)
                    .put("normalizedSizeBytes", image.file.length()).put("stage", "complete").put("status", "passed")
            }
        } catch (failure: Throwable) { report.put("status", "unavailable").put("errorType", failure.javaClass.simpleName); throw failure }
        finally {
            provider.enable(previous)
            check(cache.canonicalFile.parentFile == context.cacheDir.canonicalFile && cache.name.startsWith("art-live-cache-"))
            cache.deleteRecursively()
            File(context.filesDir, "music-artwork-online-live-image-verification.json").writeText(report.put("temporaryImageRemoved", !cache.exists()).put("generatedAtMs", System.currentTimeMillis()).toString(2))
        }
    }

    @Test fun nativeMusicBrainzSearchAndArchiveAbsenceUseOnlyOwnedSyntheticMetadata() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val provider = MusicArtworkOnline(context); val previous = provider.enabled()
        val report = JSONObject().put("fixedOriginalQueryOnly", true).put("userLibraryUploaded", false)
            .put("realReleaseCoverMatchVerified", false)
        try {
            provider.enable(true)
            val page = provider.search("Freedesk Owned Fixture 20261014", "Freedesk")
            report.put("nativeMusicBrainzTlsAndAdapter", true).put("candidateCount", page.releases.size)
            val missing = ArtworkRelease(java.util.UUID.randomUUID().toString(), "Original synthetic nonexistent release", "Freedesk", "", "", "", "")
            val fronts = provider.fronts(missing)
            assertTrue(fronts.isEmpty())
            report.put("nativeArchiveAbsenceResponse", true).put("ownNonexistentReleaseId", missing.id).put("status", "passed")
        } catch (failure: Exception) { report.put("status", "unavailable").put("errorType", failure.javaClass.simpleName); throw failure }
        finally {
            provider.enable(previous)
            File(context.filesDir, "music-artwork-online-live-verification.json").writeText(report.put("generatedAtMs", System.currentTimeMillis()).toString(2))
        }
    }
}
