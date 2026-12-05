package com.freedesk.tv

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LocalLiveImportDeviceTest {
    @Test fun privatePlaylistReloadsWithoutLosingFiveOrderedLines() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("owned-live-", ".m3u", context.filesDir)
        try {
            file.writeText("#EXTM3U\n" + (1..5).joinToString("\n") {
                "#EXTINF:-1 tvg-id=\"owned\" group-title=\"自有\",自有频道\nhttps://example.org/owned/$it.m3u8"
            })
            val source = Source("owned-local-live", "自有本地直播", Uri.fromFile(file).toString(), -1)
            val initial = CatalogRepository(context).page(source).media
            val reopened = CatalogRepository(context).page(Source.from(source.json())).media
            assertEquals(1, initial.size)
            assertEquals((1..5).map { "https://example.org/owned/$it.m3u8" }, initial.single().lines.map { it.episodes.single().url })
            assertEquals(initial, reopened)
            file.delete()
            val failure = runCatching { CatalogRepository(context).page(source) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("移动或删除"))
        } finally { file.delete() }
    }
}
