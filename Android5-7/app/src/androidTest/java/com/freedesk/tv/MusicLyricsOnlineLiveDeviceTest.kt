package com.freedesk.tv

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** External-service smoke check; run separately from deterministic owned-fixture regressions. */
class MusicLyricsOnlineLiveDeviceTest {
    @Test fun actualLrclibUsesOnlyFixedOriginalSyntheticQueryAndRestoresOptIn() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = context.getSharedPreferences("music-online", 0)
        val previous = settings.getBoolean("lrclib", false)
        val provider = MusicLyricsOnline(context)
        val report = JSONObject().put("endpoint", "https://lrclib.net/api/search").put("fixedOriginalSyntheticQueryOnly", true)
            .put("userLibraryUploaded", false).put("realRecordingMatchVerified", false)
        try {
            provider.enable(true)
            val rows = provider.search("Freedesk Owned Fixture 20261014", "Freedesk")
            assertTrue(rows.all { it.provider == "lrclib" && it.id.toLong() > 0 })
            report.put("status", "passed").put("nativeAndroidTlsAndProviderAdapter", true).put("candidateCount", rows.size)
        } catch (failure: Exception) {
            report.put("status", "unavailable").put("errorType", failure.javaClass.simpleName)
                .put("backoffUntilMs", settings.getLong("retry:${stableId("https://lrclib.net/api/search")}", 0))
            throw failure
        } finally {
            provider.enable(previous)
            File(context.filesDir, "music-lyrics-online-live-verification.json").writeText(report.toString(2))
        }
        Unit
    }
}
